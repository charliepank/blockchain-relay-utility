package com.utility.chainservice

import com.utility.chainservice.models.OperationGasCost
import com.utility.chainservice.models.TransactionResult
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.web3j.crypto.Credentials
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.SignedRawTransaction
import org.web3j.crypto.TransactionDecoder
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
        expectedGasLimit: BigInteger = BigInteger.ZERO,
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
            val gasValidationResult = validateGasLimits(decodedTx, operationName, expectedGasLimit)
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
            
            // Apply configured safety margin to gas funding
            val multiplier = BigInteger.valueOf((blockchainProperties.gas.priceMultiplier * 100).toLong())
            val exactGasCost = baseGasCost.multiply(multiplier).divide(BigInteger.valueOf(100))

            val baseGasCostFormatted = formatGasAmount(baseGasCost)
            val exactGasCostFormatted = formatGasAmount(exactGasCost)
            logger.info("Applied gas price multiplier ${blockchainProperties.gas.priceMultiplier}x: baseGasCost=$baseGasCostFormatted, fundingAmount=$exactGasCostFormatted")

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
            val fundingResult = conditionalFundingWithGas(actualWalletAddress, exactGasCost, decodedTx, operationName, clientCredentials)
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

    suspend fun conditionalFunding(
        walletAddress: String,
        totalAmountNeededWei: BigInteger
    ): TransactionResult {
        val clientCredentials = try {
            val requestAttributes = RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes
            requestAttributes.request.getAttribute("client.credentials") as? Credentials
        } catch (e: Exception) {
            logger.warn("Could not retrieve client credentials from request context: ${e.message}")
            null
        }
        return conditionalFunding(walletAddress, totalAmountNeededWei, clientCredentials)
    }

    private suspend fun conditionalFundingWithGas(
        walletAddress: String,
        exactGasCost: BigInteger,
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
                simulationRefusal(walletAddress, decodedTx, baseAmountNeeded)?.let { why ->
                    logger.warn("$NOT_SPONSORED_TAG {} for {} REFUSED, nothing sent: {}", operationName, walletAddress, why)
                    return TransactionResult(success = false, transactionHash = null, error = "Not sponsored: $why", contractAddress = decodedTx.to)
                }

                // Calculate the service fee that will be charged on this amount
                val estimatedFee = try {
                    if (clientCredentials != null) {
                        val contract = loadGasPayerContract(blockchainProperties.relayer.gasPayerContractAddress, clientCredentials)
                        contract.calculateFee(baseAmountNeeded).send()
                    } else {
                        // Fallback: estimate 5% fee if no credentials available
                        baseAmountNeeded.multiply(BigInteger.valueOf(5)).divide(BigInteger.valueOf(100))
                    }
                } catch (e: Exception) {
                    logger.warn("Could not calculate service fee for funding, using estimate: ${e.message}")
                    // Fallback: estimate 5% fee if contract call fails
                    baseAmountNeeded.multiply(BigInteger.valueOf(5)).divide(BigInteger.valueOf(100))
                }
                
                // We need to account for the fee when calculating how much to request
                // If user needs X and there's a fee of F, we need to transfer (X + F) so user gets X
                val gasAmountToTransfer = baseAmountNeeded.add(estimatedFee)
                
                val currentBalanceFormatted = formatGasAmount(currentBalance)
                val totalNeededFormatted = formatGasAmount(totalNeededForTransaction)
                val gasTransferFormatted = formatGasAmount(gasAmountToTransfer)
                val estimatedFeeFormatted = formatGasAmount(estimatedFee)
                logger.info("User has $currentBalanceFormatted, needs $totalNeededFormatted for transaction, transferring $gasTransferFormatted as gas (includes estimated fee $estimatedFeeFormatted)")
                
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

    private suspend fun conditionalFunding(
        walletAddress: String,
        totalAmountNeededWei: BigInteger,
        clientCredentials: Credentials?
    ): TransactionResult {
        return try {
            // Apply configured safety margin to funding amount
            val multiplier = BigInteger.valueOf((blockchainProperties.gas.priceMultiplier * 100).toLong())
            val adjustedAmountNeeded = totalAmountNeededWei.multiply(multiplier).divide(BigInteger.valueOf(100))

            val originalAmountFormatted = formatGasAmount(totalAmountNeededWei)
            val adjustedAmountFormatted = formatGasAmount(adjustedAmountNeeded)
            logger.info("Applied gas price multiplier ${blockchainProperties.gas.priceMultiplier}x: requestedAmount=$originalAmountFormatted, fundingAmount=$adjustedAmountFormatted")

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
            
            TransactionResult(success = true, transactionHash = null, error = null, contractAddress = null)
        } catch (e: Exception) {
            logger.error("Error during conditional funding", e)
            TransactionResult(
                success = false,
                transactionHash = null,
                error = "Conditional funding failed: ${e.message}",
                contractAddress = null
            )
        }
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
     *   - nor is one that asks for far more gas than it uses. The wallet is funded for the gas
     *     LIMIT it signed, and what it does not use stays in the wallet: sign for a million,
     *     use thirty thousand, keep the rest;
     *   - nor is one whose [topUp] is out of proportion to what the call COSTS (the gas the
     *     simulation uses, at the network's gas price).
     *
     * ⚠️ THE LAST RULE IS THE ONE THAT BOUNDS THE MONEY. Gas limit and gas price each have a
     *    limit of their own, and on 2026-12-22 a wallet signed just inside both (a 21,220-gas
     *    call for 40,000 gas at twice the price) and was paid five times the call's cost. A
     *    wallet must hold limit x price for the chain to take its transaction, so the top-up
     *    cannot be made smaller than the transaction signs for: the transaction is refused.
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
    private fun simulationRefusal(sender: String, decodedTx: RawTransaction, topUp: BigInteger): String? {
        val to = decodedTx.to
        if (to.isNullOrBlank()) return "the transaction is not a call to a contract."
        val used = try {
            val estimate = web3j.ethEstimateGas(
                org.web3j.protocol.core.methods.request.Transaction.createFunctionCallTransaction(
                    sender, null, null, null, to, BigInteger.ZERO, decodedTx.data
                )
            ).send()
            if (estimate.hasError()) {
                return "the transaction would fail if it were sent (${estimate.error?.message ?: "no reason given"})."
            }
            estimate.amountUsed
        } catch (e: Exception) {
            logger.error("$NOT_SPONSORED_TAG could not simulate a transaction from {} to {}", sender, to, e)
            return "the transaction could not be simulated, so its gas is not paid for. Try again."
        }
        val allowed = BigDecimal(used).multiply(BigDecimal.valueOf(blockchainProperties.gas.maxGasLimitOverEstimate)).toBigInteger()
        if (decodedTx.gasLimit > allowed) {
            return "the transaction asks for ${decodedTx.gasLimit} gas and would use about $used; up to $allowed is paid for."
        }
        val networkGasPrice = try {
            web3j.ethGasPrice().send().gasPrice
        } catch (e: Exception) {
            logger.error("$NOT_SPONSORED_TAG could not read the network's gas price for a top-up to {}", sender, e)
            return "the network's gas price could not be read, so the gas is not paid for. Try again."
        }
        val cost = used.multiply(networkGasPrice)
        val mostPaid = BigDecimal(cost).multiply(BigDecimal.valueOf(blockchainProperties.gas.maxTopUpOverSimulatedCost)).toBigInteger()
        if (topUp > mostPaid) {
            return "the wallet would need $topUp wei and the call costs about $cost wei at the network's gas price; up to $mostPaid is paid for. Sign it with a gas limit and gas price nearer to what it uses."
        }
        return null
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

    suspend fun validateGasLimits(
        decodedTx: RawTransaction,
        operationName: String = "",
        expectedGasLimit: BigInteger = BigInteger.ZERO
    ): TransactionResult {
        return try {
            logger.debug("Validating gas limits for transaction to: ${decodedTx.to}, operation: $operationName")
            
            val userProvidedGas = decodedTx.gasLimit
            
            // Get user's gas price from transaction
            val userGasPrice = try {
                decodedTx.gasPrice
            } catch (e: UnsupportedOperationException) {
                // EIP-1559 transaction
                val transaction = decodedTx.transaction
                if (transaction is org.web3j.crypto.transaction.type.Transaction1559) {
                    transaction.maxFeePerGas
                } else {
                    gasProvider.gasPrice // Fallback
                }
            }
            
            // Calculate total cost and check against maximum
            val totalCost = userProvidedGas.multiply(userGasPrice)
            val maxAllowedCost = BigInteger.valueOf(blockchainProperties.gas.maxGasCostWei)
            
            // Determine gas limit to validate against
            val gasLimitToValidate = if (expectedGasLimit > BigInteger.ZERO) {
                // Use operation-specific limit with 20% buffer for gas price fluctuations.
                // ⚠️ AN EXPECTATION ONLY EVER TIGHTENS. It is the caller's own figure, so it is
                //    never allowed to lift the configured maximum: a caller naming a huge
                //    expectation would otherwise have no limit at all.
                val bufferMultiplier = BigInteger.valueOf(120)
                val divisor = BigInteger.valueOf(100)
                expectedGasLimit.multiply(bufferMultiplier).divide(divisor)
                    .min(BigInteger.valueOf(blockchainProperties.gas.maxGasLimit))
            } else {
                // Fall back to configured maximum gas limit
                BigInteger.valueOf(blockchainProperties.gas.maxGasLimit)
            }
            
            // Get current network gas price for comparison
            val currentNetworkGasPrice = web3j.ethGasPrice().send().gasPrice
            // Apply multiplier properly with decimal precision (e.g., 3.2 -> 320/100)
            val multiplierScaled = (blockchainProperties.gas.maxGasPriceMultiplier * 100).toLong()
            val maxAllowedGasPrice = currentNetworkGasPrice.multiply(BigInteger.valueOf(multiplierScaled)).divide(BigInteger.valueOf(100))
            
            val userGasPriceFormatted = formatGasAmount(userGasPrice)
            val maxGasPriceFormatted = formatGasAmount(maxAllowedGasPrice)
            val totalCostFormatted = formatGasAmount(totalCost)
            val maxCostFormatted = formatGasAmount(maxAllowedCost)
            
            logger.info("Gas validation: operation=$operationName, userGasLimit=$userProvidedGas, expectedGasLimit=$expectedGasLimit, maxAllowedGasLimit=$gasLimitToValidate, userGasPrice=$userGasPriceFormatted, maxGasPrice=$maxGasPriceFormatted, totalCost=$totalCostFormatted, maxCost=$maxCostFormatted")

            // Check total cost, whatever the caller expects (see above: an expectation only tightens)
            if (totalCost > maxAllowedCost) {
                logger.warn("Transaction exceeds maximum cost: ${formatGasAmount(totalCost)} > ${formatGasAmount(maxAllowedCost)}")
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Transaction cost too high: ${formatGasAmount(totalCost)}, maximum allowed ${formatGasAmount(maxAllowedCost)}"
                )
            }

            // Check gas limit against operation-specific or maximum limit
            if (userProvidedGas > gasLimitToValidate) {
                val errorMsg = if (expectedGasLimit > BigInteger.ZERO) {
                    "Gas limit exceeds expected for operation '$operationName': provided ${formatGasAmount(userProvidedGas.multiply(userGasPrice))}, maximum allowed ${formatGasAmount(gasLimitToValidate.multiply(userGasPrice))} (includes 20% buffer)"
                } else {
                    "Gas limit too high: provided ${formatGasAmount(userProvidedGas.multiply(userGasPrice))}, maximum allowed ${formatGasAmount(gasLimitToValidate.multiply(userGasPrice))}"
                }
                logger.warn(errorMsg)
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = errorMsg
                )
            }

            // Check gas price (prevent paying excessive gas prices)
            if (userGasPrice > maxAllowedGasPrice) {
                logger.warn("User provided excessive gas price: $userGasPrice > $maxAllowedGasPrice")
                return TransactionResult(
                    success = false,
                    transactionHash = null,
                    error = "Gas price too high: provided ${formatGasAmount(userGasPrice)}, maximum allowed ${formatGasAmount(maxAllowedGasPrice)} (current network: ${formatGasAmount(currentNetworkGasPrice)})"
                )
            }

            logger.debug("Gas limits validation passed")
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
}