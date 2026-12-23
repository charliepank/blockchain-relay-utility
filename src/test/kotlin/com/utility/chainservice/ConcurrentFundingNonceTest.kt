package com.utility.chainservice

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.TransactionDecoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthCall
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGetBalance
import org.web3j.protocol.core.methods.response.EthGetTransactionCount
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthSendTransaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.gas.StaticGasProvider
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Two top-ups asked for in the same second, as on 18 Dec 2026: both read the gas payer wallet's
 * pending count before either had been broadcast, both were sent with nonce 574, and the second
 * was refused ("nonce too low: next nonce 575, tx nonce 574").
 *
 * The chain is mocked at the JSON-RPC level, and behaves like one: the count rises only when a
 * transaction is accepted, and a transaction whose nonce is already used is refused.
 */
class ConcurrentFundingNonceTest {

    private val gasPayerContract = "0x1234567890123456789012345678901234567890"
    private val clientCredentials = Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318")
    private val requestedWei = BigInteger("100000000000000")
    private val firstNonce = 574

    private lateinit var web3j: Web3j
    private val accepted = AtomicInteger(0)
    private val usedNonces = Collections.synchronizedList(mutableListOf<Int>())
    /** How many reads of the count give an answer that is one transaction behind. */
    private val staleReads = AtomicInteger(0)

    @BeforeEach
    fun setUp() {
        web3j = mock()

        val fee = EthCall().apply { result = Numeric.toHexStringWithPrefixZeroPadded(BigInteger("1000"), 64) }
        val feeRequest = requestOf(fee)
        whenever(web3j.ethCall(any(), any())).thenReturn(feeRequest)
        whenever(web3j.ethGetBalance(any(), anyOrNull())).thenAnswer {
            requestOf(EthGetBalance().apply { result = "0x0" })
        }

        // The simulation of each top-up, which sizes its gas limit.
        whenever(web3j.ethEstimateGas(any())).thenAnswer {
            requestOf(EthEstimateGas().apply { result = "0xcb20" })
        }

        // The count is what the chain holds when the question arrives; the answer takes a moment.
        whenever(web3j.ethGetTransactionCount(any(), any())).thenAnswer {
            val request = mock<Request<*, EthGetTransactionCount>>()
            doAnswer {
                var count = firstNonce + accepted.get()
                if (staleReads.getAndUpdate { if (it > 0) it - 1 else 0 } > 0 && count > firstNonce) count -= 1
                Thread.sleep(150)
                EthGetTransactionCount().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(count.toLong())) }
            }.whenever(request).send()
            request
        }

        whenever(web3j.ethSendRawTransaction(any())).thenAnswer { invocation ->
            val signedHex = invocation.getArgument<String>(0)
            val nonce = TransactionDecoder.decode(signedHex).nonce.toInt()
            val response = EthSendTransaction()
            synchronized(accepted) {
                val next = firstNonce + accepted.get()
                if (nonce < next) {
                    response.error = Response.Error(-32000, "nonce too low: next nonce $next, tx nonce $nonce")
                } else {
                    accepted.incrementAndGet()
                    usedNonces.add(nonce)
                    response.result = Hash.sha3(signedHex)
                }
            }
            requestOf(response)
        }

        whenever(web3j.ethGetTransactionReceipt(any())).thenAnswer { invocation ->
            val hash = invocation.getArgument<String>(0)
            requestOf(EthGetTransactionReceipt().apply {
                result = TransactionReceipt().apply {
                    transactionHash = hash
                    status = "0x1"
                    setBlockNumber("0x10")
                    setGasUsed("0x5208")
                }
            })
        }
    }

    private fun <T : Response<*>> requestOf(response: T): Request<*, T> {
        val request = mock<Request<*, T>>()
        doReturn(response).whenever(request).send()
        return request
    }

    private fun service() = BlockchainRelayService(
        web3j,
        StaticGasProvider(BigInteger.valueOf(1_000_000L), BigInteger.valueOf(100_000L)),
        8453L,
        BlockchainProperties().apply {
            relayer = RelayerProperties(gasPayerContractAddress = gasPayerContract)
            gas = GasProperties()
            receipt = ReceiptProperties(pollingIntervalMs = 10, pollingAttempts = 50)
        },
        null
    )

    /** One fund-wallet request, on its own thread with its own request context, as the server runs it. */
    private fun fund(service: BlockchainRelayService, wallet: String) = runBlocking {
        val request = MockHttpServletRequest()
        request.setAttribute("client.credentials", clientCredentials)
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
        try {
            service.transferGasToUser(wallet, requestedWei, clientCredentials)
        } finally {
            RequestContextHolder.resetRequestAttributes()
        }
    }

    @Test
    fun `two top-ups asked for together are sent with consecutive nonces and both succeed`() {
        val service = service()
        val wallets = listOf("0x00000000000000000000000000000000000000aa", "0x00000000000000000000000000000000000000bb")
        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<com.utility.chainservice.models.TransactionResult>())

        val threads = wallets.map { wallet ->
            thread {
                start.await()
                results.add(fund(service, wallet))
            }
        }
        start.countDown()
        threads.forEach { it.join(20_000) }

        assertEquals(2, results.size)
        results.forEach { assertTrue(it.success, "both top-ups must go through; got: ${it.error}") }
        assertEquals(listOf(firstNonce, firstNonce + 1), usedNonces.sorted())
    }

    @Test
    fun `a nonce the node calls too low is read again once and the top-up goes through`() {
        // A node that has not yet seen the wallet's last transaction answers one behind.
        accepted.set(1)
        staleReads.set(1)

        val result = fund(service(), "0x00000000000000000000000000000000000000aa")

        assertTrue(result.success, "error: ${result.error}")
        assertEquals(listOf(firstNonce + 1), usedNonces.toList())
    }

    @Test
    fun `a nonce still too low on the second reading is a failure, not a loop`() {
        accepted.set(1)
        staleReads.set(5)

        val result = fund(service(), "0x00000000000000000000000000000000000000aa")

        assertTrue(!result.success)
        assertTrue(result.error!!.contains("nonce too low"), "error: ${result.error}")
    }
}
