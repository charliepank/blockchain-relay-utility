package com.utility.chainservice.contracts

import org.web3j.abi.FunctionEncoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.abi.datatypes.Type
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.RemoteCall
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.Contract
import org.web3j.tx.TransactionManager
import org.web3j.tx.RawTransactionManager
import org.web3j.tx.gas.ContractGasProvider
import org.web3j.tx.response.PollingTransactionReceiptProcessor
import java.math.BigInteger

class GasPayerContract(
    contractAddress: String,
    web3j: Web3j,
    transactionManager: TransactionManager,
    gasProvider: ContractGasProvider
) : Contract(
    BINARY,
    contractAddress,
    web3j,
    transactionManager,
    gasProvider
) {
    

    fun fundAndRelay(
        signerAddress: String,
        gasAmount: BigInteger,
        weiValue: BigInteger
    ): RemoteCall<TransactionReceipt> {
        return executeRemoteCallTransaction(fundAndRelayFunction(signerAddress, gasAmount), weiValue)
    }

    fun calculateFee(gasAmount: BigInteger): RemoteCall<BigInteger> {
        val function = Function(
            FUNC_CALCULATE_FEE,
            listOf(Uint256(gasAmount)) as List<Type<*>>,
            listOf(object : TypeReference<Uint256>() {})
        )
        return executeRemoteCallSingleValueReturn(function, BigInteger::class.java)
    }

    fun feePercentage(): RemoteCall<BigInteger> {
        val function = Function(
            FUNC_FEE_PERCENTAGE,
            emptyList<Type<*>>(),
            listOf(object : TypeReference<Uint256>() {})
        )
        return executeRemoteCallSingleValueReturn(function, BigInteger::class.java)
    }

    fun minFee(): RemoteCall<BigInteger> {
        val function = Function(
            FUNC_MIN_FEE,
            emptyList<Type<*>>(),
            listOf(object : TypeReference<Uint256>() {})
        )
        return executeRemoteCallSingleValueReturn(function, BigInteger::class.java)
    }

    fun feeRecipient(): RemoteCall<String> {
        val function = Function(
            FUNC_FEE_RECIPIENT,
            emptyList<Type<*>>(),
            listOf(object : TypeReference<Address>() {})
        )
        return executeRemoteCallSingleValueReturn(function, String::class.java)
    }

    companion object {
        const val FUNC_FUND_AND_RELAY = "fundAndRelay"
        const val FUNC_CALCULATE_FEE = "calculateFee"
        const val FUNC_FEE_PERCENTAGE = "feePercentage"
        const val FUNC_MIN_FEE = "minFee"
        const val FUNC_FEE_RECIPIENT = "feeRecipient"
        
        // Empty binary as we're not deploying, just interacting
        const val BINARY = "0x"

        private fun fundAndRelayFunction(signerAddress: String, gasAmount: BigInteger) = Function(
            FUNC_FUND_AND_RELAY,
            listOf(
                Address(signerAddress),
                Uint256(gasAmount)
            ) as List<Type<*>>,
            emptyList()
        )

        /** The call data of fundAndRelay, for simulating the call that [fundAndRelay] sends. */
        fun fundAndRelayData(signerAddress: String, gasAmount: BigInteger): String =
            FunctionEncoder.encode(fundAndRelayFunction(signerAddress, gasAmount))

        fun load(
            contractAddress: String,
            web3j: Web3j,
            credentials: Credentials,
            gasProvider: ContractGasProvider,
            chainId: Long
        ): GasPayerContract {
            val transactionManager = RawTransactionManager(web3j, credentials, chainId)
            return GasPayerContract(contractAddress, web3j, transactionManager, gasProvider)
        }

        /**
         * Loads the contract with a transaction manager that polls for receipts every
         * [receiptPollingIntervalMs] ms, up to [receiptPollingAttempts] times, instead of
         * web3j's default 15s interval, and that sends the wallet's transactions one at a time
         * (see [OneAtATimeTransactionManager]).
         */
        fun load(
            contractAddress: String,
            web3j: Web3j,
            credentials: Credentials,
            gasProvider: ContractGasProvider,
            chainId: Long,
            receiptPollingIntervalMs: Long,
            receiptPollingAttempts: Int
        ): GasPayerContract {
            val receiptProcessor = PollingTransactionReceiptProcessor(web3j, receiptPollingIntervalMs, receiptPollingAttempts)
            // One at a time per wallet: two overlapping sends otherwise sign with the same nonce.
            val transactionManager = OneAtATimeTransactionManager(web3j, credentials, chainId, receiptProcessor)
            return GasPayerContract(contractAddress, web3j, transactionManager, gasProvider)
        }

        fun load(
            contractAddress: String,
            web3j: Web3j,
            transactionManager: TransactionManager,
            gasProvider: ContractGasProvider
        ): GasPayerContract {
            return GasPayerContract(contractAddress, web3j, transactionManager, gasProvider)
        }
    }
}