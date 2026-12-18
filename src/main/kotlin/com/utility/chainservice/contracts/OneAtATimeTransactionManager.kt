package com.utility.chainservice.contracts

import org.slf4j.LoggerFactory
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.methods.response.EthSendTransaction
import org.web3j.tx.RawTransactionManager
import org.web3j.tx.response.TransactionReceiptProcessor
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/**
 * Sends a wallet's transactions one at a time.
 *
 * web3j's RawTransactionManager reads the wallet's pending transaction count, signs with it and
 * broadcasts. Two sends for one wallet that overlap both read the count before either has been
 * broadcast, both sign with the same nonce, and the node refuses the second ("nonce too low").
 * On 18 Dec 2026 that refused a buyer's gas top-up.
 *
 * Here the read, the signing and the broadcast are held under one lock per wallet and chain, so
 * the next send reads a count that includes the one before it. The lock is released once the
 * node has the transaction; waiting for the receipt happens outside it.
 *
 * The chain stays the only source of the nonce: no counter is kept here to drift. Where a node
 * answers a moment behind and calls the nonce too low, the count is read again, once.
 *
 * The lock is per process. Two processes spending from one wallet can still collide.
 */
class OneAtATimeTransactionManager(
    web3j: Web3j,
    credentials: Credentials,
    chainId: Long,
    receiptProcessor: TransactionReceiptProcessor
) : RawTransactionManager(web3j, credentials, chainId, receiptProcessor) {

    private val lock: Any = locks.computeIfAbsent("$chainId:${credentials.address.lowercase()}") { Any() }

    override fun sendTransaction(
        gasPrice: BigInteger?,
        gasLimit: BigInteger?,
        to: String?,
        data: String?,
        value: BigInteger?,
        constructor: Boolean
    ): EthSendTransaction = oneAtATime { super.sendTransaction(gasPrice, gasLimit, to, data, value, constructor) }

    override fun sendEIP1559Transaction(
        chainId: Long,
        maxPriorityFeePerGas: BigInteger?,
        maxFeePerGas: BigInteger?,
        gasLimit: BigInteger?,
        to: String?,
        data: String?,
        value: BigInteger?,
        constructor: Boolean
    ): EthSendTransaction = oneAtATime {
        super.sendEIP1559Transaction(chainId, maxPriorityFeePerGas, maxFeePerGas, gasLimit, to, data, value, constructor)
    }

    private fun oneAtATime(send: () -> EthSendTransaction): EthSendTransaction = synchronized(lock) {
        val first = send()
        if (!nonceTooLow(first)) return first
        logger.warn("Node refused the nonce as too low; reading the count again once: {}", first.error.message)
        send()
    }

    private fun nonceTooLow(response: EthSendTransaction): Boolean =
        response.hasError() && response.error.message?.contains("nonce too low", ignoreCase = true) == true

    companion object {
        private val logger = LoggerFactory.getLogger(OneAtATimeTransactionManager::class.java)
        private val locks = ConcurrentHashMap<String, Any>()
    }
}
