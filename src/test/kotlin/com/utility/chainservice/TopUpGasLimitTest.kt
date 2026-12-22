package com.utility.chainservice

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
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
import org.web3j.tx.gas.DefaultGasProvider
import org.web3j.tx.gas.StaticGasProvider
import org.web3j.utils.Numeric
import java.io.IOException
import java.math.BigInteger
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * The funding wallet's own top-up transaction (fundAndRelay) signs for the gas the call uses,
 * not for web3j's default of 9,000,000.
 *
 * A chain takes a transaction only from a wallet holding gas limit x gas price + value, however
 * little of the limit is burnt. On 2026-12-22 at 11:49 UTC the funding wallet held
 * 59,111,306,938,576 wei and was asked to send a top-up of 254,773,365,274 wei. At 6,600,000 wei
 * per gas a 9,000,000 limit meant the node wanted 59,654,773,365,274 wei and refused it
 * ("insufficient funds for gas * price + value"): a wallet holding enough for hundreds of
 * top-ups could not send one.
 *
 * Web3j is mocked at the JSON-RPC level so the real GasPayerContract and transaction manager run.
 */
@DisplayName("A top-up signs for the gas it uses")
class TopUpGasLimitTest {

    private val gasPayerContract = "0x1234567890123456789012345678901234567890"
    private val userWallet = "0x00000000000000000000000000000000000000aa"
    private val clientCredentials = Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318")
    private val gasPrice = BigInteger.valueOf(6_600_000L)

    private lateinit var web3j: Web3j
    private val sent = AtomicReference<RawTransaction?>(null)

    @BeforeEach
    fun setUp() {
        web3j = mock()
        val request = MockHttpServletRequest()
        request.setAttribute("client.credentials", clientCredentials)
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        // calculateFee(uint256) view
        val fee = requestOf(EthCall().apply { result = Numeric.toHexStringWithPrefixZeroPadded(BigInteger("42000000000"), 64) })
        whenever(web3j.ethCall(any(), any())).thenReturn(fee)
        val balance = requestOf(EthGetBalance().apply { result = "0x0" })
        whenever(web3j.ethGetBalance(any(), anyOrNull())).thenReturn(balance)
        val nonce = requestOf(EthGetTransactionCount().apply { result = "0x1" })
        whenever(web3j.ethGetTransactionCount(any(), any())).thenReturn(nonce)

        whenever(web3j.ethSendRawTransaction(any())).thenAnswer { invocation ->
            val signedHex = invocation.getArgument<String>(0)
            sent.set(TransactionDecoder.decode(signedHex))
            requestOf(EthSendTransaction().apply { result = Hash.sha3(signedHex) })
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

    @AfterEach
    fun tearDown() {
        RequestContextHolder.resetRequestAttributes()
    }

    private fun <T : Response<*>> requestOf(response: T): Request<*, T> {
        val request = mock<Request<*, T>>()
        doReturn(response).whenever(request).send()
        return request
    }

    private fun simulationUses(gas: Long) {
        val estimate = requestOf(EthEstimateGas().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(gas)) })
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimate)
    }

    /** The service as production builds it: a gas provider whose limit is web3j's default. */
    private fun service() = BlockchainRelayService(
        web3j,
        StaticGasProvider(gasPrice, DefaultGasProvider.GAS_LIMIT),
        8453L,
        BlockchainProperties().apply {
            relayer = RelayerProperties(gasPayerContractAddress = gasPayerContract)
            gas = GasProperties(priceMultiplier = 1.1)
            receipt = ReceiptProperties(pollingIntervalMs = 10, pollingAttempts = 50)
        },
        null
    )

    private fun fund(wei: Long) = runBlocking { service().conditionalFunding(userWallet, BigInteger.valueOf(wei)) }

    @Test
    fun `the top-up is signed for one and a half times the gas a simulation of it uses`() {
        simulationUses(52_000)

        val result = fund(381_609_150_084)

        assertTrue(result.success, "error: ${result.error}")
        assertEquals(BigInteger.valueOf(78_000), sent.get()!!.gasLimit)
    }

    @Test
    fun `the top-up of 11h49 can be sent by a wallet holding what the funding wallet held`() {
        simulationUses(52_000)

        val result = fund(381_609_150_084)

        assertTrue(result.success, "error: ${result.error}")
        val tx = sent.get()!!
        val nodeWants = tx.gasLimit.multiply(gasPrice).add(tx.value)
        assertTrue(nodeWants < BigInteger("59111306938576"), "the node would want $nodeWants wei")
    }

    @Test
    fun `a top-up the simulation says would fail is not sent`() {
        val reverted = requestOf(EthEstimateGas().apply { error = Response.Error(3, "execution reverted") })
        whenever(web3j.ethEstimateGas(any())).thenReturn(reverted)

        val result = fund(381_609_150_084)

        assertFalse(result.success)
        assertTrue(result.error!!.contains("execution reverted"), result.error)
        verify(web3j, never()).ethSendRawTransaction(any())
    }

    @Test
    fun `a top-up whose simulation cannot be run is not sent`() {
        val unreachable = mock<Request<*, EthEstimateGas>>()
        doThrow(IOException("connection reset")).whenever(unreachable).send()
        whenever(web3j.ethEstimateGas(any())).thenReturn(unreachable)

        val result = fund(381_609_150_084)

        assertFalse(result.success)
        assertTrue(result.error!!.contains("could not be simulated"), result.error)
        assertTrue(result.error!!.contains("connection reset"), result.error)
        verify(web3j, never()).ethSendRawTransaction(any())
    }

    @Test
    fun `a top-up is not sent when the node does not reply to the simulation`() {
        val silent = mock<Request<*, EthEstimateGas>>()
        doThrow(SocketTimeoutException("timeout")).whenever(silent).send()
        whenever(web3j.ethEstimateGas(any())).thenReturn(silent)

        val result = fund(381_609_150_084)

        assertFalse(result.success)
        assertTrue(result.error!!.contains("Gas transfer not sent: it could not be simulated"), result.error)
        // Nothing is signed or broadcast: not even the funding wallet's nonce is asked for.
        verify(web3j, never()).ethGetTransactionCount(any(), any())
        verify(web3j, never()).ethSendRawTransaction(any())
    }

    @Test
    fun `the proportion is a setting`() {
        assertEquals(1.5, GasProperties().topUpGasLimitOverEstimate)
    }
}
