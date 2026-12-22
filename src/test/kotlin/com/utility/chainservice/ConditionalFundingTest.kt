package com.utility.chainservice

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Covers the fund-wallet path (public conditionalFunding), as seen in production on 7 Dec 2026:
 * the gas top-up was mined in ~1s but reported ~15s later (web3j's default receipt polling),
 * and a successful receipt was then turned into a failure by a balance wait that the user's own
 * spending made unreachable. The receipt's hash was also dropped.
 *
 * Web3j is mocked at the JSON-RPC level so the real GasPayerContract / RawTransactionManager /
 * PollingTransactionReceiptProcessor code runs.
 */
class ConditionalFundingTest {

    private val gasPayerContract = "0x1234567890123456789012345678901234567890"
    private val userWallet = "0x00000000000000000000000000000000000000aa"
    private val clientCredentials = Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318")

    // conditionalFunding applies the 1.2 price multiplier: 100_000_000_000_000 -> 120_000_000_000_000
    private val requestedWei = BigInteger("100000000000000")
    private val adjustedWei = BigInteger("120000000000000")
    private val fee = BigInteger("1000")

    private lateinit var web3j: Web3j
    private val sentHash = AtomicReference<String?>(null)
    private val receiptPolls = AtomicInteger(0)

    @BeforeEach
    fun setUp() {
        web3j = mock()
        val request = MockHttpServletRequest()
        request.setAttribute("client.credentials", clientCredentials)
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        // calculateFee(uint256) view
        val ethCall = EthCall().apply { result = Numeric.toHexStringWithPrefixZeroPadded(fee, 64) }
        val callRequest = requestOf(ethCall)
        whenever(web3j.ethCall(any(), any())).thenReturn(callRequest)

        // the simulation of the gas payer's own transaction, which sizes its gas limit
        val estimate = EthEstimateGas().apply { result = "0xcb20" }
        val estimateRequest = requestOf(estimate)
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimateRequest)

        // nonce for the gas payer's own transaction
        val nonce = EthGetTransactionCount().apply { result = "0x1" }
        val nonceRequest = requestOf(nonce)
        whenever(web3j.ethGetTransactionCount(any(), any())).thenReturn(nonceRequest)

        // fundAndRelay: return the real hash of the signed tx (RawTransactionManager verifies it)
        whenever(web3j.ethSendRawTransaction(any())).thenAnswer { invocation ->
            val signedHex = invocation.getArgument<String>(0)
            val hash = Hash.sha3(signedHex)
            sentHash.set(hash)
            requestOf(EthSendTransaction().apply { result = hash })
        }
    }

    @AfterEach
    fun tearDown() {
        RequestContextHolder.resetRequestAttributes()
    }

    private fun <T : org.web3j.protocol.core.Response<*>> requestOf(response: T): Request<*, T> {
        val request = mock<Request<*, T>>()
        doReturn(response).whenever(request).send()
        return request
    }

    private fun properties(intervalMs: Long, attempts: Int) = BlockchainProperties().apply {
        relayer = RelayerProperties(gasPayerContractAddress = gasPayerContract)
        gas = GasProperties()
        receipt = ReceiptProperties(pollingIntervalMs = intervalMs, pollingAttempts = attempts)
    }

    private fun service(props: BlockchainProperties) = BlockchainRelayService(
        web3j,
        StaticGasProvider(BigInteger.valueOf(1_000_000L), BigInteger.valueOf(100_000L)),
        8453L,
        props,
        null
    )

    /** Balances returned by successive eth_getBalance calls; the last one repeats. */
    private fun balances(vararg values: BigInteger) {
        val calls = AtomicInteger(0)
        whenever(web3j.ethGetBalance(any(), anyOrNull())).thenAnswer {
            val index = minOf(calls.getAndIncrement(), values.size - 1)
            requestOf(EthGetBalance().apply { result = Numeric.encodeQuantity(values[index]) })
        }
    }

    /** The receipt is missing for the first [missingPolls] polls, then present with [status]. */
    private fun receiptAfter(missingPolls: Int, status: String = "0x1") {
        whenever(web3j.ethGetTransactionReceipt(any())).thenAnswer {
            val poll = receiptPolls.getAndIncrement()
            val response = EthGetTransactionReceipt()
            if (poll >= missingPolls) {
                response.result = TransactionReceipt().apply {
                    transactionHash = sentHash.get()
                    this.status = status
                    setBlockNumber("0x10")
                    setGasUsed("0x5208")
                }
            }
            requestOf(response)
        }
    }

    @Test
    fun `successful receipt is success even when the user spends their balance before it is read again`() = runBlocking {
        // Production 7 Dec 2026: balance below target, top-up mined, then the user's own payment
        // mined and the balance dropped below the target before any later read.
        balances(BigInteger.ZERO, BigInteger("374904319018"))
        receiptAfter(missingPolls = 0)

        val result = service(properties(intervalMs = 10, attempts = 50)).conditionalFunding(userWallet, requestedWei)

        assertTrue(result.success, "A status-1 receipt proves the transfer; got error: ${result.error}")
        assertNull(result.error)
        assertNotNull(sentHash.get())
        assertEquals(sentHash.get(), result.transactionHash)
    }

    @Test
    fun `successful top-up returns the receipt's transaction hash`() = runBlocking {
        // Balance rises to the target straight away, so only the hash is under test.
        balances(BigInteger.ZERO, adjustedWei)
        receiptAfter(missingPolls = 0)

        val result = service(properties(intervalMs = 10, attempts = 50)).conditionalFunding(userWallet, requestedWei)

        assertTrue(result.success, "error: ${result.error}")
        assertNotNull(result.transactionHash, "the gas tx hash must be given to the caller")
        assertEquals(sentHash.get(), result.transactionHash)
    }

    @Test
    fun `gas payer receipt is polled at the configured interval, not web3j's 15s default`() = runBlocking {
        // Mined ~1s after sending: the first receipt poll misses, the next one finds it.
        balances(BigInteger.ZERO, adjustedWei)
        receiptAfter(missingPolls = 1)

        val started = System.currentTimeMillis()
        val result = service(properties(intervalMs = 100, attempts = 50)).conditionalFunding(userWallet, requestedWei)
        val elapsed = System.currentTimeMillis() - started

        assertTrue(result.success, "error: ${result.error}")
        assertTrue(receiptPolls.get() >= 2, "receipt should have been polled again after a miss")
        assertTrue(elapsed < 5_000, "receipt took ${elapsed}ms; expected ~100ms polling, not 15s")
    }

    @Test
    fun `receipt never arriving within the configured attempts is a failure`() = runBlocking {
        balances(BigInteger.ZERO)
        receiptAfter(missingPolls = Int.MAX_VALUE)

        val started = System.currentTimeMillis()
        val result = service(properties(intervalMs = 10, attempts = 3)).conditionalFunding(userWallet, requestedWei)
        val elapsed = System.currentTimeMillis() - started

        assertFalse(result.success)
        assertNotNull(result.error)
        assertTrue(elapsed < 5_000, "should give up after 3 x 10ms polls, took ${elapsed}ms")
    }

    @Test
    fun `reverted receipt is a failure`() = runBlocking {
        balances(BigInteger.ZERO)
        receiptAfter(missingPolls = 0, status = "0x0")

        val result = service(properties(intervalMs = 10, attempts = 50)).conditionalFunding(userWallet, requestedWei)

        assertFalse(result.success)
        assertNotNull(result.error)
    }

    @Test
    fun `sufficient balance skips the transfer and is success with no hash`() = runBlocking {
        balances(adjustedWei)

        val result = service(properties(intervalMs = 10, attempts = 50)).conditionalFunding(userWallet, requestedWei)

        assertTrue(result.success)
        assertNull(result.transactionHash)
        verify(web3j, never()).ethSendRawTransaction(any())
    }

    @Test
    fun `receipt polling defaults to 1000ms and 120 attempts`() {
        val defaults = BlockchainProperties().receipt
        assertEquals(1000L, defaults.pollingIntervalMs)
        assertEquals(120, defaults.pollingAttempts)
    }
}
