package com.utility.chainservice

import com.utility.chainservice.models.OperationGasCost
import com.utility.chainservice.models.TransactionResult
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.crypto.Credentials
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.SignedRawTransaction
import org.web3j.crypto.TransactionDecoder
import org.web3j.crypto.TransactionEncoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.gas.ContractGasProvider
import org.web3j.utils.Numeric
import com.utility.chainservice.contracts.GasPayerContract
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

@Service
class BlockchainRelayService(
    private val web3j: Web3j,
    private val gasProvider: ContractGasProvider,
    private val chainId: Long,
    private val blockchainProperties: BlockchainProperties,
    private val cryptoPriceService: CryptoPriceService? = null
) {


    private val logger = LoggerFactory.getLogger(BlockchainRelayService::class.java)

    companion object {
        /** Every log line about refusing to sponsor a transaction starts with this. */
        const val NOT_SPONSORED_TAG = "NOT SPONSORED"

        /** What a signature adds to a transaction's size, as the L1 fee oracle counts it. */
        private const val SIGNATURE_BYTES = 68
    }
    
    private suspend fun formatGasAmount(weiAmount: BigInteger): String {
        return try {
            if (cryptoPriceService == null) {
                return "$weiAmount wei"
            }
            
            val nativeCoin = cryptoPriceService.getNativeCoinSymbol(chainId.toInt())
            val nativeAmount = BigDecimal(weiAmount).divide(BigDecimal("1000000000000000000"), 18, RoundingMode.HALF_UP)
            
            // Format in scientific notation
            val nativeFormatted = "%.2E".format(nativeAmount)
            
            // Get USD value (this already handles failures gracefully)
            val usdValue = cryptoPriceService.convertWeiToUsd(weiAmount.toString(), chainId.toInt())
            val usdFormatted = "%.2E".format(usdValue)
            
            "$nativeCoin:$nativeFormatted(USD:$usdFormatted)"
        } catch (e: Exception) {
            logger.debug("Failed to format gas amount with prices: ${e.message}")
            "$weiAmount wei"
        }
    }

    suspend fun relayTransaction(signedTransactionHex: String): TransactionResult {
        logger.error("relayTransaction() method is disabled - this method spends relayer funds and breaks user transaction signatures")
        return TransactionResult(
            success = false,
            transactionHash = null,
            error = "relayTransaction() is disabled - use processTransactionWithGasTransfer() instead"
        )
        
        /* DISABLED - This method was dangerous:
        return try {
            logger.info("Relaying transaction: ${signedTransactionHex.substring(0, 20)}...")

            val txInfo = decodeTransactionWithSender(signedTransactionHex, "")
            val decodedTx = txInfo.transaction
            
            val nonce = web3j.ethGetTransactionCount(
                "0x0000000000000000000000000000000000000000", // disabled method
                DefaultBlockParameterName.PENDING
            ).send().transactionCount

            val gasPrice = gasProvider.gasPrice
            val gasLimit = gasProvider.gasLimit

            val rawTransaction = RawTransaction.createTransaction(
                nonce,
                gasPrice,
                gasLimit,
                decodedTx.to,
                decodedTx.value,
                decodedTx.data
            )

            val signedTransaction = org.web3j.crypto.TransactionEncoder.signMessage(
                rawTransaction,
                chainId,
                null // disabled method
            )

            val transactionHash = web3j.ethSendRawTransaction(
                Numeric.toHexString(signedTransaction)
            ).send()

            if (transactionHash.hasError()) {
                logger.error("Transaction relay failed: ${transactionHash.error.message}")
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = transactionHash.error.message
                )
            }

            val txHash = transactionHash.transactionHash
            logger.info("Transaction relayed successfully: $txHash")

            val receipt = waitForTransactionReceipt(txHash)
            if (receipt?.isStatusOK == true) {
                TransactionResult(
                    success = true,
                    transactionHash = txHash
                )
            } else {
                TransactionResult(
                    success = false,
                    transactionHash = txHash,
                    error = "Transaction failed on blockchain"
                )
            }

        } catch (e: Exception) {
            logger.error("Error relaying transaction", e)
            TransactionResult(
                success = false,
                transactionHash = null,
                error = e.message ?: "Unknown error occurred"
            )
        }
        */
    }

    suspend fun processTransactionWithGasTransfer(
        userWalletAddress: String, 
        signedTransactionHex: String, 
        operationName: String,
        clientCredentials: Credentials? = null
    ): TransactionResult {
        return try {
            logger.info("Processing transaction with gas transfer for user: $userWalletAddress, operation: $operationName")

            // Extract transaction details and sender address in one operation
            val txInfo = decodeTransactionWithSender(signedTransactionHex, userWalletAddress)
            val decodedTx = txInfo.transaction
            val actualWalletAddress = txInfo.senderAddress

            // ⚠️ GAS IS PAID FOR; MONEY IS NOT. A transaction that sends native tokens is never
            //    sponsored. The top-up used to be sized as gas PLUS the transaction's own value:
            //    on 2026-12-22 a caller handed over plain ETH transfers from a wallet that held
            //    almost nothing, each was made up to what it was sending, and the funding wallet
            //    was emptied in nine minutes. Refused whatever the wallet holds, so there is one
            //    rule and no balance to race against.
            val transactionValue = decodedTx.value ?: BigInteger.ZERO
            if (transactionValue.signum() != 0) {
                logger.warn(
                    "$NOT_SPONSORED_TAG {} for {} REFUSED, nothing sent: the transaction sends {} wei to {}",
                    operationName, actualWalletAddress, transactionValue, decodedTx.to
                )
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Not sponsored: the transaction sends $transactionValue wei. Gas is paid for; a transaction that sends native tokens is not.",
                    contractAddress = decodedTx.to
                )
            }
            
            // SECURITY: Validate gas limits against maximum allowed costs before funding
            val gasValidationResult = validateGasLimits(decodedTx, operationName)
            if (!gasValidationResult.success) {
                logger.error("Gas validation failed: ${gasValidationResult.error}")
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Gas validation failed: ${gasValidationResult.error}",
                    contractAddress = decodedTx.to
                )
            }
            
            val userGasLimit = decodedTx.gasLimit
            
            // Calculate exact gas cost based on transaction type
            val baseGasCost = try {
                // Legacy transaction: gasPrice * gasLimit
                decodedTx.gasPrice.multiply(userGasLimit)
            } catch (e: UnsupportedOperationException) {
                // EIP-1559 transaction: need to access the underlying transaction
                val transaction = decodedTx.transaction
                if (transaction is org.web3j.crypto.transaction.type.Transaction1559) {
                    transaction.maxFeePerGas.multiply(userGasLimit)
                } else {
                    // Fallback: use our gas provider estimate
                    logger.warn("Could not determine gas cost from transaction, using fallback estimate")
                    val fallbackGasPrice = gasProvider.getGasPrice(operationName)
                    fallbackGasPrice.multiply(userGasLimit)
                }
            }
            
            // ⚠️ NOTHING IS ADDED. What the wallet must hold is its gas limit at its fee, plus the
            //    chain's L1 data fee, read from the chain's oracle for this very transaction.
            //    (Until 2026-12-22 the gas was multiplied by priceMultiplier to cover that fee.)
            val l1 = try {
                l1Fee((signedTransactionHex.removePrefix("0x").length + 1) / 2)
            } catch (e: Exception) {
                logger.error("$NOT_SPONSORED_TAG could not read the L1 fee for {} from {}", operationName, actualWalletAddress, e)
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Not sponsored: the chain's L1 fee could not be read, so the gas is not paid for. Try again.",
                    contractAddress = decodedTx.to
                )
            }
            val exactGasCost = baseGasCost.add(l1)
            logger.info("Wallet must hold ${formatGasAmount(exactGasCost)}: gas ${formatGasAmount(baseGasCost)} plus L1 fee ${formatGasAmount(l1)}")

            // Calculate the service fee that will be charged by the contract
            // We need to check this upfront to ensure user has enough for gas + fee
            val serviceFee = try {
                // Only calculate fee if we have client credentials (required for contract calls)
                if (clientCredentials != null) {
                    val contract = loadGasPayerContract(blockchainProperties.relayer.gasPayerContractAddress, clientCredentials)
                    contract.calculateFee(exactGasCost).send()
                } else {
                    // Fallback: estimate 5% fee if no credentials available
                    exactGasCost.multiply(BigInteger.valueOf(5)).divide(BigInteger.valueOf(100))
                }
            } catch (e: Exception) {
                logger.warn("Could not calculate service fee upfront, using estimate: ${e.message}")
                // Fallback: estimate 5% fee if contract call fails
                exactGasCost.multiply(BigInteger.valueOf(5)).divide(BigInteger.valueOf(100))
            }
            
            logger.debug("Gas cost calculation: exactGasCost=$exactGasCost, serviceFee=$serviceFee")
            
            // Total amount needed = exact gas cost + service fee. Never the transaction's value: see above.
            val totalAmountNeeded = exactGasCost.add(serviceFee)
            
            val gasCostFormatted = formatGasAmount(exactGasCost)
            val serviceFeeFormatted = formatGasAmount(serviceFee)
            val transactionValueFormatted = formatGasAmount(transactionValue)
            val totalNeededFormatted = formatGasAmount(totalAmountNeeded)
            
            logger.info("Transaction requires: gasLimit=$userGasLimit, exactGasCost=$gasCostFormatted, serviceFee=$serviceFeeFormatted, transactionValue=$transactionValueFormatted, totalNeeded=$totalNeededFormatted")

            // Handle conditional funding if needed - pass exact gas cost separately
            val fundingResult = conditionalFundingWithGas(actualWalletAddress, exactGasCost, l1, decodedTx, operationName, clientCredentials)
            if (!fundingResult.success) {
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = fundingResult.error,
                    contractAddress = decodedTx.to
                )
            }

            // Forward the original signed transaction unchanged
            val transactionHash = web3j.ethSendRawTransaction(signedTransactionHex).send()

            if (transactionHash.hasError()) {
                logger.error("Transaction forwarding failed: ${transactionHash.error.message}")
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = transactionHash.error.message,
                    contractAddress = decodedTx.to
                )
            }

            val txHash = transactionHash.transactionHash
            logger.info("Transaction forwarded successfully: $txHash")

            val receipt = waitForTransactionReceipt(txHash)
            if (receipt?.isStatusOK == true) {
                TransactionResult(
                    success = true,
                    transactionHash = txHash,
                    contractAddress = decodedTx.to
                )
            } else {
                TransactionResult(
                    success = false,
                    transactionHash = txHash,
                    error = "Transaction failed on blockchain",
                    contractAddress = decodedTx.to
                )
            }

        } catch (e: Exception) {
            logger.error("Error processing transaction with gas transfer", e)
            TransactionResult(
                success = false,
                transactionHash = null,
                error = e.message ?: "Unknown error occurred",
                contractAddress = null
            )
        }
    }

    suspend fun transferGasToUser(
        userAddress: String, 
        gasAmount: BigInteger,
        clientCredentials: Credentials? = null
    ): TransactionResult {
        return try {
            // Require client credentials - no fallback to relayer wallet
            val credentials = clientCredentials 
                ?: return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Client wallet credentials required - no wallet configured for this API key"
                )
            
            val gasAmountFormatted = formatGasAmount(gasAmount)
            logger.info("Transferring $gasAmountFormatted to user: $userAddress via Gas Payer Contract using client wallet ${credentials.address}")
            
            // Load contract with the appropriate credentials
            val contractAddress = blockchainProperties.relayer.gasPayerContractAddress
            if (contractAddress.isBlank()) {
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Gas Payer Contract not configured (GAS_PAYER_CONTRACT_ADDRESS missing)"
                )
            }
            
            // Calculate fee that will be charged by the contract
            val fee = loadGasPayerContract(contractAddress, credentials).calculateFee(gasAmount).send()
            val totalAmount = gasAmount.add(fee)
            val feeFormatted = formatGasAmount(fee)
            val totalFormatted = formatGasAmount(totalAmount)
            logger.info("Gas transfer: amount=$gasAmountFormatted, fee=$feeFormatted, total=$totalFormatted from client wallet ${credentials.address}")

            // ⚠️ SIGNED FOR THE GAS IT USES, NOT FOR web3j's DEFAULT OF 9,000,000. A chain takes a
            //    transaction only from a wallet holding limit x price + value, however little of
            //    the limit is burnt. On 2026-12-22 the funding wallet held enough for hundreds of
            //    top-ups and could not send one: at a 9,000,000 limit the node wanted more than
            //    it held ("insufficient funds for gas * price + value").
            val gasLimit = when (val limit = topUpGasLimit(credentials.address, contractAddress, userAddress, gasAmount, totalAmount)) {
                is TopUpGasLimit.Signed -> limit.gasLimit
                is TopUpGasLimit.WouldFail -> {
                    logger.warn("TOP-UP NOT SENT to $userAddress, nothing spent: a simulation of it from ${credentials.address} fails: ${limit.reason}")
                    return TransactionResult(
                        success = false,
                        transactionHash = null,
                        error = "Gas transfer not sent: a simulation of it fails: ${limit.reason}"
                    )
                }
                is TopUpGasLimit.NotSimulated -> {
                    logger.warn("TOP-UP NOT SENT to $userAddress, nothing spent: it could not be simulated from ${credentials.address}: ${limit.reason}")
                    return TransactionResult(
                        success = false,
                        transactionHash = null,
                        error = "Gas transfer not sent: it could not be simulated: ${limit.reason}"
                    )
                }
            }
            val contract = loadGasPayerContract(contractAddress, credentials, signingFor(gasLimit))

            // Call fundAndRelay with the total amount (gas + fee)
            val receipt = contract.fundAndRelay(
                userAddress,
                gasAmount,
                totalAmount
            ).send()

            if (receipt?.isStatusOK == true) {
                logger.info("Gas transferred successfully to user via contract: ${receipt.transactionHash}")
                TransactionResult(
                    success = true,
                    transactionHash = receipt.transactionHash
                )
            } else {
                logger.error("Gas transfer via contract failed: ${receipt?.revertReason ?: "Unknown error"}")
                TransactionResult(
                    success = false,
                    transactionHash = receipt?.transactionHash,
                    error = "Gas transfer transaction failed: ${receipt?.revertReason ?: "Unknown error"}"
                )
            }

        } catch (e: Exception) {
            logger.error("Error transferring gas to user via contract", e)
            TransactionResult(
                success = false,
                transactionHash = null,
                error = e.message ?: "Unknown error occurred"
            )
        }
    }

    private sealed interface TopUpGasLimit {
        data class Signed(val gasLimit: BigInteger) : TopUpGasLimit
        data class WouldFail(val reason: String) : TopUpGasLimit
        data class NotSimulated(val reason: String) : TopUpGasLimit
    }

    /**
     * The gas limit the funding wallet's own fundAndRelay is signed for:
     * top-up-gas-limit-over-estimate times what a simulation of it uses.
     *
     * A simulation that FAILS (the call would revert, or the wallet cannot pay for it) means the
     * top-up is not sent: a revert we broadcast is a revert we pay for. Nor is it sent when the
     * simulation could not be RUN: a node that does not answer the simulation is not going to
     * take the transaction either, and there is no limit to sign for that is not a guess.
     */
    private fun topUpGasLimit(
        from: String,
        contractAddress: String,
        userAddress: String,
        gasAmount: BigInteger,
        totalAmount: BigInteger
    ): TopUpGasLimit {
        val estimate = try {
            web3j.ethEstimateGas(
                org.web3j.protocol.core.methods.request.Transaction.createFunctionCallTransaction(
                    from, null, null, null, contractAddress, totalAmount,
                    GasPayerContract.fundAndRelayData(userAddress, gasAmount)
                )
            ).send()
        } catch (e: Exception) {
            return TopUpGasLimit.NotSimulated(e.message ?: e.javaClass.simpleName)
        }
        if (estimate.hasError()) {
            return TopUpGasLimit.WouldFail(estimate.error.message ?: "no reason given")
        }
        val used = estimate.amountUsed
        val gasLimit = BigDecimal(used).multiply(BigDecimal.valueOf(blockchainProperties.gas.topUpGasLimitOverEstimate)).toBigInteger()
        logger.info("Top-up to $userAddress: a simulation uses $used gas; signing it for $gasLimit")
        return TopUpGasLimit.Signed(gasLimit)
    }

    /** The configured gas provider's prices, with [gasLimit] as the limit of every call. */
    private fun signingFor(gasLimit: BigInteger): ContractGasProvider = object : ContractGasProvider {
        override fun getGasPrice(contractFunc: String?): BigInteger = gasProvider.getGasPrice(contractFunc)
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun getGasPrice(): BigInteger = gasProvider.gasPrice
        override fun getGasLimit(contractFunc: String?): BigInteger = gasLimit
        @Deprecated("Deprecated in Java")
        override fun getGasLimit(): BigInteger = gasLimit
    }

    /**
     * Loads the gas payer contract so that receipts of its transactions are polled at the
     * configured interval (blockchain.receipt.*), not web3j's 15s default.
     */
    private fun loadGasPayerContract(
        contractAddress: String,
        credentials: Credentials,
        gasProvider: ContractGasProvider = this.gasProvider
    ): GasPayerContract {
        return GasPayerContract.load(
            contractAddress,
            web3j,
            credentials,
            gasProvider,
            chainId,
            blockchainProperties.receipt.pollingIntervalMs,
            blockchainProperties.receipt.pollingAttempts
        )
    }

    /** What a wallet must hold for a call ([wei]), or why it is given nothing ([refusal]). */
    internal data class CallFunding(val wei: BigInteger?, val refusal: String?)

    /** The call a wallet says it is about to send, in the shape a signed one is checked in. */
    private fun statedCall(to: String, data: String, gasLimit: BigInteger, maxFeePerGas: BigInteger): RawTransaction =
        RawTransaction.createTransaction(chainId, BigInteger.ZERO, gasLimit, to, BigInteger.ZERO, data, maxFeePerGas, maxFeePerGas)

    /**
     * The L1 data fee the chain will charge for a signed transaction of [signedSize] bytes, asked
     * of the chain's own oracle (l1FeeOracleAddress; an OP Stack chain's GasPriceOracle). Zero
     * where none is configured. The oracle answers with the fee's upper bound for that size.
     */
    private fun l1Fee(signedSize: Int): BigInteger {
        val oracle = blockchainProperties.gas.l1FeeOracleAddress
        if (oracle.isBlank()) return BigInteger.ZERO
        val call = FunctionEncoder.encode(
            Function("getL1FeeUpperBound", listOf(Uint256(signedSize.toLong())), listOf(object : TypeReference<Uint256>() {}))
        )
        val answer = web3j.ethCall(Transaction.createEthCallTransaction(null, oracle, call), DefaultBlockParameterName.LATEST).send()
        if (answer.hasError() || (answer.value?.length ?: 0) < 66) {
            throw IllegalStateException(answer.error?.message ?: "the oracle gave no answer")
        }
        return BigInteger(answer.value.substring(2).take(64), 16)
    }

    /**
     * What a wallet must hold to send the call [data] to [to], signed for [gasLimit] at
     * [maxFeePerGas]: exactly gasLimit x maxFeePerGas, plus the L1 data fee.
     *
     * ⚠️ NOTHING IS ADDED. The chain takes a transaction only from a wallet holding its gas
     *    limit at its maximum fee (and, on an OP Stack chain, the L1 fee), so that is what the
     *    wallet is brought up to. The two numbers are the wallet's own, and are held to the
     *    three limits a signed transaction is held to: validateGasLimits here (maximum fee per
     *    gas, maximum cost), and simulationRefusal when a top-up is needed (the whole sum
     *    against what a simulation says the call costs).
     */
    internal suspend fun walletMustHold(to: String, data: String, gasLimit: BigInteger, maxFeePerGas: BigInteger): CallFunding {
        val call = statedCall(to, data, gasLimit, maxFeePerGas)
        val valid = validateGasLimits(call, "wallet_funding")
        if (!valid.success) return CallFunding(null, valid.error ?: "the gas asked for could not be checked.")
        val l1 = try {
            l1Fee(TransactionEncoder.encode(call).size + SIGNATURE_BYTES)
        } catch (e: Exception) {
            logger.error("$NOT_SPONSORED_TAG could not read the L1 fee for a call to {}", to, e)
            return CallFunding(null, "the chain's L1 fee could not be read, so the gas is not paid for. Try again.")
        }
        return CallFunding(gasLimit.multiply(maxFeePerGas).add(l1), null)
    }

    /**
     * Brings [walletAddress] up to what it must hold to send the call (see [walletMustHold]),
     * or refuses. [clientCredentials] is the wallet the top-up is paid from.
     *
     * ⚠️ THIS IS NOT PROOF THE CALL IS HARMLESS. Against a contract the caller wrote, a
     *    simulation says whatever its author wants. Which contract may be called is the
     *    calling service's check, not this one's.
     */
    suspend fun fundForCall(
        walletAddress: String,
        to: String,
        data: String,
        gasLimit: BigInteger,
        maxFeePerGas: BigInteger,
        clientCredentials: Credentials?
    ): TransactionResult {
        fun refused(why: String?): TransactionResult {
            logger.warn("$NOT_SPONSORED_TAG funding for a call from {} to {} REFUSED, nothing sent: {}", walletAddress, to, why)
            return TransactionResult(success = false, transactionHash = null, error = "Not sponsored: $why", contractAddress = to)
        }
        return try {
            val funding = walletMustHold(to, data, gasLimit, maxFeePerGas)
            val wei = funding.wei ?: return refused(funding.refusal)
            val held = web3j.ethGetBalance(walletAddress, DefaultBlockParameterName.LATEST).send().balance
            if (held >= wei) {
                logger.info("Wallet {} already holds {} wei, the {} it must hold for this call; nothing sent", walletAddress, held, wei)
                return TransactionResult(success = true, transactionHash = null, error = null, contractAddress = null)
            }
            simulationRefusal(walletAddress, statedCall(to, data, gasLimit, maxFeePerGas), wei, wei.subtract(gasLimit.multiply(maxFeePerGas)))?.let { return refused(it) }
            logger.info(
                "FUNDING A CALL: wallet {} must hold {} wei ({} gas at {} wei, plus L1 fee {}) and holds {}",
                walletAddress, wei, gasLimit, maxFeePerGas, wei.subtract(gasLimit.multiply(maxFeePerGas)), held
            )
            topUpTo(walletAddress, wei, clientCredentials)
        } catch (e: Exception) {
            logger.error("Error funding a call for {}", walletAddress, e)
            TransactionResult(success = false, transactionHash = null, error = "Conditional funding failed: ${e.message}", contractAddress = null)
        }
    }

    private suspend fun conditionalFundingWithGas(
        walletAddress: String,
        exactGasCost: BigInteger,
        l1Fee: BigInteger,
        decodedTx: RawTransaction,
        operationName: String,
        clientCredentials: Credentials?
    ): TransactionResult {
        return try {
            // Check user's current AVAX balance
            val currentBalance = web3j.ethGetBalance(walletAddress, DefaultBlockParameterName.LATEST).send().balance
            
            // What the wallet needs is its gas, and nothing else.
            val totalNeededForTransaction = exactGasCost
            
            // Only transfer if user doesn't have enough for the gas
            if (currentBalance < totalNeededForTransaction) {
                // Calculate the base amount we need to transfer
                val baseAmountNeeded = totalNeededForTransaction.subtract(currentBalance)

                // Money is about to leave, so first ask the chain what this transaction would do.
                simulationRefusal(walletAddress, decodedTx, totalNeededForTransaction, l1Fee)?.let { why ->
                    logger.warn("$NOT_SPONSORED_TAG {} for {} REFUSED, nothing sent: {}", operationName, walletAddress, why)
                    return TransactionResult(success = false, transactionHash = null, error = "Not sponsored: $why", contractAddress = decodedTx.to)
                }

                // The wallet is sent what it is short of. The contract's fee is added by
                // transferGasToUser, on top; it is not the wallet's and is not added here.
                val gasAmountToTransfer = baseAmountNeeded
                logger.info("User has ${formatGasAmount(currentBalance)}, needs ${formatGasAmount(totalNeededForTransaction)} for transaction, transferring ${formatGasAmount(gasAmountToTransfer)}")
                
                val gasTransferResult = transferGasToUser(walletAddress, gasAmountToTransfer, clientCredentials)
                if (!gasTransferResult.success) {
                    logger.error("Failed to transfer gas to user: ${gasTransferResult.error}")
                    return TransactionResult(
                        success = false,
                        transactionHash = null,
                        error = "Failed to transfer gas to user: ${gasTransferResult.error}",
                        contractAddress = null
                    )
                }
                
                // Wait for balance to update with retry mechanism
                // The user should have at least totalNeededForTransaction after the transfer
                val updatedBalance = waitForBalanceUpdate(walletAddress, currentBalance, totalNeededForTransaction)
                if (updatedBalance == null) {
                    logger.error("Balance update timeout after gas transfer")
                    return TransactionResult(
                        success = false,
                        transactionHash = null,
                        error = "Balance update timeout after gas transfer",
                        contractAddress = null
                    )
                }
                
                val updatedBalanceFormatted = formatGasAmount(updatedBalance)
                val previousBalanceFormatted = formatGasAmount(currentBalance)
                logger.info("User balance after gas transfer: $updatedBalanceFormatted (was $previousBalanceFormatted)")
            } else {
                val currentBalanceFormatted = formatGasAmount(currentBalance)
                val totalNeededFormatted = formatGasAmount(totalNeededForTransaction)
                logger.info("User already has sufficient balance ($currentBalanceFormatted >= $totalNeededFormatted), skipping transfer")
            }
            
            TransactionResult(success = true, transactionHash = null, error = null, contractAddress = null)
            
        } catch (e: Exception) {
            logger.error("Error in conditional funding", e)
            TransactionResult(
                success = false,
                transactionHash = null,
                error = e.message ?: "Unknown error in funding",
                contractAddress = null
            )
        }
    }

    /** Sends [walletAddress] what it is short of [adjustedAmountNeeded], if anything. */
    private suspend fun topUpTo(
        walletAddress: String,
        adjustedAmountNeeded: BigInteger,
        clientCredentials: Credentials?
    ): TransactionResult {
            // Check user's current AVAX balance
            val currentBalance = web3j.ethGetBalance(walletAddress, DefaultBlockParameterName.LATEST).send().balance

            // Only transfer if user doesn't have enough for the entire transaction
            if (currentBalance < adjustedAmountNeeded) {
                val amountNeeded = adjustedAmountNeeded.subtract(currentBalance)
                val currentBalanceFormatted = formatGasAmount(currentBalance)
                val totalNeededFormatted = formatGasAmount(adjustedAmountNeeded)
                val amountNeededFormatted = formatGasAmount(amountNeeded)
                logger.info("User has $currentBalanceFormatted, needs $totalNeededFormatted, transferring $amountNeededFormatted")

                val gasTransferResult = transferGasToUser(walletAddress, amountNeeded, clientCredentials)
                if (!gasTransferResult.success) {
                    logger.error("Failed to transfer gas to user: ${gasTransferResult.error}")
                    return TransactionResult(
                        success = false,
                        transactionHash = null,
                        error = "Failed to transfer gas to user: ${gasTransferResult.error}",
                        contractAddress = null
                    )
                }

                // A status-1 receipt proves the transfer. The balance is not waited on: the user may
                // already be spending it (their own payment can mine before any later read).
                logger.info("Gas top-up confirmed for $walletAddress: ${gasTransferResult.transactionHash}")
                return TransactionResult(
                    success = true,
                    transactionHash = gasTransferResult.transactionHash,
                    error = null,
                    contractAddress = null
                )
            } else {
                val currentBalanceFormatted = formatGasAmount(currentBalance)
                val totalNeededFormatted = formatGasAmount(adjustedAmountNeeded)
                logger.info("User already has sufficient balance ($currentBalanceFormatted >= $totalNeededFormatted), skipping transfer")
            }
            
            return TransactionResult(success = true, transactionHash = null, error = null, contractAddress = null)
    }

    private suspend fun waitForBalanceUpdate(
        userAddress: String, 
        previousBalance: BigInteger, 
        requiredAmount: BigInteger
    ): BigInteger? {
        return try {
            var attempts = 0
            val maxAttempts = 15 // 30 seconds max (15 * 2 seconds)
            
            while (attempts < maxAttempts) {
                val currentBalance = web3j.ethGetBalance(userAddress, DefaultBlockParameterName.LATEST).send().balance
                
                // Check if balance has increased and is sufficient
                if (currentBalance > previousBalance && currentBalance >= requiredAmount) {
                    logger.info("Balance updated successfully after ${attempts + 1} attempts")
                    return currentBalance
                }
                
                // Even if balance increased but still not sufficient, continue waiting
                if (currentBalance > previousBalance) {
                    logger.debug("Balance partially updated (${formatGasAmount(currentBalance)}), still waiting for full update (need ${formatGasAmount(requiredAmount)})")
                } else {
                    logger.debug("Balance not yet updated (attempt ${attempts + 1}/$maxAttempts): ${formatGasAmount(currentBalance)}")
                }
                
                Thread.sleep(2000)
                attempts++
            }
            
            // Final check after all attempts
            val finalBalance = web3j.ethGetBalance(userAddress, DefaultBlockParameterName.LATEST).send().balance
            if (finalBalance >= requiredAmount) {
                val finalBalanceFormatted = formatGasAmount(finalBalance)
                logger.info("Balance sufficient after timeout period: $finalBalanceFormatted")
                return finalBalance
            }
            
            logger.warn("Balance update timeout after $maxAttempts attempts. Final balance: ${formatGasAmount(finalBalance)}, required: ${formatGasAmount(requiredAmount)}")
            null
        } catch (e: Exception) {
            logger.error("Error waiting for balance update", e)
            null
        }
    }

    suspend fun waitForTransactionReceipt(transactionHash: String): TransactionReceipt? {
        return try {
            var attempts = 0
            val maxAttempts = 30

            while (attempts < maxAttempts) {
                val receiptResponse = web3j.ethGetTransactionReceipt(transactionHash).send()
                val receipt = receiptResponse.result

                if (receipt != null) {
                    return receipt
                }

                Thread.sleep(2000)
                attempts++
            }

            logger.warn("Transaction receipt not found after $maxAttempts attempts for tx: $transactionHash")
            null
        } catch (e: Exception) {
            logger.error("Error waiting for transaction receipt", e)
            null
        }
    }

    fun getOperationGasCosts(operations: List<Pair<String, String>>): List<OperationGasCost> {
        return operations.map { (operation, gasFunction) ->
            val gasLimit = gasProvider.getGasLimit(gasFunction).toLong()
            val gasPrice = gasProvider.getGasPrice(gasFunction)
            val totalCostWei = gasPrice.multiply(BigInteger.valueOf(gasLimit))
            val totalCostAvax = weiToAvax(totalCostWei)

            OperationGasCost(
                operation = operation,
                gasLimit = gasLimit,
                gasPriceWei = gasPrice,
                totalCostWei = totalCostWei,
                totalCostAvax = totalCostAvax
            )
        }
    }

    private fun weiToAvax(wei: BigInteger): String {
        val weiDecimal = BigDecimal(wei)
        val avaxDecimal = weiDecimal.divide(BigDecimal("1000000000000000000"), 18, RoundingMode.HALF_UP)
        return avaxDecimal.stripTrailingZeros().toPlainString()
    }

    data class DecodedTransactionInfo(
        val transaction: RawTransaction,
        val senderAddress: String
    )

    /**
     * Why a wallet is not topped up for [decodedTx], or null when it may be.
     *
     * The transaction is simulated FROM ITS OWN SENDER (an earlier version, removed on
     * 2025-08-07, simulated from the relayer, which fails for any call only the user may make):
     *
     *   - a call that would fail is not paid for;
     *   - nor is one for which the wallet [mustHold] more than maxOverSimulatedCost times what
     *     the call COSTS: the gas the simulation uses at the network's gas price, plus the
     *     chain's L1 fee ([l1Fee]).
     *
     * ⚠️ THAT ONE PROPORTION BOUNDS THE MONEY, AND IS THE ONLY HEADROOM THERE IS. A wallet is
     *    funded for the gas LIMIT it signs at the FEE it signs, and keeps what it does not burn.
     *    Until 2026-12-22 the limit and the fee each had a proportion of its own (2x and 5x)
     *    and a third covered the top-up (3x); a wallet signed just inside them and was paid
     *    five times a call's cost. One figure for the whole sum cannot be stacked. It has to
     *    leave room for a wallet's gas limit over its own estimate, its fee over the network's
     *    price, and for either (or the L1 fee) moving before the transaction is sent.
     *
     * A simulation that cannot be run is a refusal, not a pass.
     *
     * ⚠️ ONLY ASKED WHEN A TOP-UP IS NEEDED. A wallet that holds its own gas costs us nothing,
     *    and what the services sign and pay for themselves must not start failing on an estimate.
     *
     * ⚠️ THIS IS NOT PROOF THE CALL IS HARMLESS. Against a contract the caller wrote, a
     *    simulation says whatever its author wants. Which contract may be called is the
     *    calling service's check, not this one's.
     */
    private fun simulationRefusal(sender: String, decodedTx: RawTransaction, mustHold: BigInteger, l1Fee: BigInteger): String? {
        val to = decodedTx.to
        if (to.isNullOrBlank()) return "the transaction is not a call to a contract."
        val simulated = simulate(sender, to, decodedTx.data)
        val used = simulated.used ?: return simulated.refusal
        val networkGasPrice = try {
            web3j.ethGasPrice().send().gasPrice
        } catch (e: Exception) {
            logger.error("$NOT_SPONSORED_TAG could not read the network's gas price for a top-up to {}", sender, e)
            return "the network's gas price could not be read, so the gas is not paid for. Try again."
        }
        val cost = used.multiply(networkGasPrice).add(l1Fee)
        val mostPaid = BigDecimal(cost).multiply(BigDecimal.valueOf(blockchainProperties.gas.maxOverSimulatedCost)).toBigInteger()
        if (mustHold > mostPaid) {
            return "the wallet would have to hold $mustHold wei for it (${decodedTx.gasLimit} gas at ${feePerGas(decodedTx)} wei) and the call costs about $cost wei ($used gas at the network's $networkGasPrice wei); up to $mostPaid is paid for. Sign it with a gas limit and fee nearer to what it uses."
        }
        return null
    }

    /** The gas a call uses ([used]), or why it is not paid for ([refusal]). */
    private data class Simulated(val used: BigInteger?, val refusal: String?)

    /** Simulates the call [data] to [to] from [sender] itself, with no value. */
    private fun simulate(sender: String, to: String, data: String?): Simulated = try {
        val estimate = web3j.ethEstimateGas(
            org.web3j.protocol.core.methods.request.Transaction.createFunctionCallTransaction(
                sender, null, null, null, to, BigInteger.ZERO, data
            )
        ).send()
        if (estimate.hasError()) {
            Simulated(null, "the transaction would fail if it were sent (${estimate.error?.message ?: "no reason given"}).")
        } else {
            Simulated(estimate.amountUsed, null)
        }
    } catch (e: Exception) {
        logger.error("$NOT_SPONSORED_TAG could not simulate a transaction from {} to {}", sender, to, e)
        Simulated(null, "the transaction could not be simulated, so its gas is not paid for. Try again.")
    }

    private fun decodeTransactionWithSender(signedTransactionHex: String, fallbackAddress: String): DecodedTransactionInfo {
        val decodedTx = TransactionDecoder.decode(signedTransactionHex)
        val senderAddress = try {
            (decodedTx as SignedRawTransaction).from
        } catch (e: Exception) {
            logger.warn("Could not extract wallet address from signed transaction, using fallback address")
            fallbackAddress
        }
        return DecodedTransactionInfo(decodedTx, senderAddress)
    }

    /**
     * The two limits every sponsored transaction is held to, whatever its wallet holds: the most
     * it may bid per gas (maxGasPriceWei) and the most it may cost in all (maxGasCostWei: its gas
     * limit at that bid). Both are plain figures in wei from settings; nothing is asked of the
     * network.
     *
     * The third and last limit, maxOverSimulatedCost, is in [simulationRefusal]: it needs a
     * simulation, and is asked only when money is about to be sent.
     */
    suspend fun validateGasLimits(decodedTx: RawTransaction, operationName: String = ""): TransactionResult {
        return try {
            val gasPrice = feePerGas(decodedTx)
            val maxGasPrice = BigInteger.valueOf(blockchainProperties.gas.maxGasPriceWei)
            if (gasPrice > maxGasPrice) {
                logger.warn("Gas price too high for {}: {} > {} wei per gas", operationName, gasPrice, maxGasPrice)
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Gas price too high: provided $gasPrice wei per gas, maximum allowed $maxGasPrice"
                )
            }
            val totalCost = decodedTx.gasLimit.multiply(gasPrice)
            val maxAllowedCost = BigInteger.valueOf(blockchainProperties.gas.maxGasCostWei)
            if (totalCost > maxAllowedCost) {
                logger.warn("Transaction exceeds maximum cost for {}: {} > {} wei", operationName, totalCost, maxAllowedCost)
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Transaction cost too high: ${formatGasAmount(totalCost)}, maximum allowed ${formatGasAmount(maxAllowedCost)}"
                )
            }
            TransactionResult(success = true, transactionHash = null)
        } catch (e: Exception) {
            logger.error("Error validating gas limits", e)
            TransactionResult(
                success = false,
                transactionHash = null,
                error = "Gas validation failed: ${e.message}"
            )
        }
    }

    /** What a transaction bids per gas: its gas price, or its maximum fee per gas. */
    private fun feePerGas(tx: RawTransaction): BigInteger = try {
        tx.gasPrice
    } catch (e: UnsupportedOperationException) {
        (tx.transaction as? org.web3j.crypto.transaction.type.Transaction1559)?.maxFeePerGas ?: gasProvider.gasPrice
    }
}