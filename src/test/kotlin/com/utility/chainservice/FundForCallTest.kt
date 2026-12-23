package com.utility.chainservice

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.EthCall
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGasPrice
import org.web3j.protocol.core.methods.response.EthGetBalance
import org.web3j.tx.gas.StaticGasProvider
import org.web3j.utils.Numeric
import java.math.BigInteger

/**
 * A wallet is funded FOR A CALL IT IS ABOUT TO SEND, and it is sent exactly what the chain makes
 * it hold to send it: the gas limit it will sign for, at the maximum fee it will sign for, plus
 * the L1 data fee the chain's own oracle quotes. Nothing is guessed and no margin is added.
 *
 * The wallet states its two numbers and each is held to this service's own reading, by the same
 * rules a signed transaction is held to: the gas limit against a simulation of the call, the fee
 * against the network's gas price, and the top-up against what the call costs.
 *
 * Funding used to be asked for by amount alone. The calling service did the sizing with three
 * multipliers of its own (1.2 x 1.1 x 3), this one added 1.1, and on 2026-12-22 a caller was sent
 * four times the cost of a transfer it never made.
 *
 * The figures are production's, December 2026: a USDC transfer simulates at 62,976 gas, the
 * network's gas price is 6,000,000 wei, and the web app's wallet signs for 75,571 gas at a
 * maximum fee of 7,000,000.
 */
@DisplayName("A wallet is funded for a call with exactly what it must hold to send it")
class FundForCallTest {

    private val web3j: Web3j = mock()
    private val wallet = "0x78A67E815db3D0D60F5018F1DbFF173fFB25afBD"
    private val usdc = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    private val oracle = "0x420000000000000000000000000000000000000F"
    private val transfer = "0xa9059cbb" + "00".repeat(12) + "00000000000000000000000000000000000e8c4a" + "00".repeat(31) + "0a"
    private val gasLimit = BigInteger.valueOf(75_571)
    private val maxFee = BigInteger.valueOf(7_000_000)
    private val l1Fee = BigInteger.valueOf(3_187_958_356)

    private fun serviceWith(l1FeeOracle: String) = BlockchainRelayService(
        web3j,
        StaticGasProvider(BigInteger.valueOf(6_000_000), BigInteger.valueOf(100_000L)),
        8453L,
        BlockchainProperties().apply {
            relayer = RelayerProperties(gasPayerContractAddress = "0x1234567890123456789012345678901234567890")
            gas = GasProperties(maxGasPriceWei = 50_000_000, maxGasCostWei = 73_000_000_000_000, maxOverSimulatedCost = 1.5, l1FeeOracleAddress = l1FeeOracle)
        },
        null
    )
    private val service = serviceWith(oracle)

    private fun <T : Response<*>> requestOf(response: T): Request<*, T> {
        val request = mock<Request<*, T>>()
        doReturn(response).whenever(request).send()
        return request
    }

    @BeforeEach
    fun chain() {
        val price = requestOf(EthGasPrice().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(6_000_000)) })
        whenever(web3j.ethGasPrice()).thenReturn(price)
        val quoted = requestOf(EthCall().apply { result = Numeric.toHexStringWithPrefixZeroPadded(l1Fee, 64) })
        whenever(web3j.ethCall(any(), any())).thenReturn(quoted)
        walletHolds(0)
        simulationUses(62_976)
    }

    private fun walletHolds(wei: Long) {
        val balance = requestOf(EthGetBalance().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(wei)) })
        whenever(web3j.ethGetBalance(any(), anyOrNull())).thenReturn(balance)
    }

    private fun simulationUses(gas: Long) {
        val estimate = requestOf(EthEstimateGas().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(gas)) })
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimate)
    }

    // No client credentials: a top-up, if one is reached, fails for want of a wallet and says so,
    // which is how these tests tell "refused" from "went on to be topped up".
    private fun fund(limit: Long = 75_571, fee: Long = 7_000_000, with: BlockchainRelayService = service) =
        runBlocking { with.fundForCall(wallet, usdc, transfer, BigInteger.valueOf(limit), BigInteger.valueOf(fee), null) }

    private fun refused(result: com.utility.chainservice.models.TransactionResult, saying: String) {
        assertFalse(result.success)
        assertTrue(result.error!!.contains(saying), result.error)
        assertFalse(result.error!!.contains("credentials"), result.error)
        verify(web3j, never()).ethSendRawTransaction(any())
    }

    @Test
    fun `the wallet must hold its gas limit at its maximum fee, plus the L1 fee the chain quotes, and not a wei more`() {
        val funding = runBlocking { service.walletMustHold(usdc, transfer, gasLimit, maxFee) }

        assertNull(funding.refusal)
        assertEquals(BigInteger.valueOf(75_571L * 7_000_000L).add(l1Fee), funding.wei)
    }

    @Test
    fun `the L1 fee is asked of the configured oracle, never assumed`() {
        runBlocking { service.walletMustHold(usdc, transfer, gasLimit, maxFee) }

        val asked = argumentCaptor<Transaction>()
        verify(web3j).ethCall(asked.capture(), any())
        assertEquals(oracle.lowercase(), asked.firstValue.to.lowercase())
    }

    @Test
    fun `on a chain with no L1 fee oracle configured there is no L1 fee`() {
        val funding = runBlocking { serviceWith("").walletMustHold(usdc, transfer, gasLimit, maxFee) }

        assertEquals(BigInteger.valueOf(75_571L * 7_000_000L), funding.wei)
        verify(web3j, never()).ethCall(any(), any())
    }

    @Test
    fun `an oracle that cannot be read is a refusal, not a fee of nothing`() {
        whenever(web3j.ethCall(any(), any())).thenThrow(RuntimeException("node unreachable"))

        refused(fund(), "L1 fee")
    }

    @Test
    fun `what the web app's wallet signs for goes on to be topped up`() {
        val result = fund()

        assertFalse(result.success)
        assertTrue(result.error!!.contains("credentials"), result.error)
    }

    @Test
    fun `the call is simulated from the wallet itself, to the contract, with its data and no value`() {
        fund()

        val simulated = argumentCaptor<Transaction>()
        verify(web3j).ethEstimateGas(simulated.capture())
        assertEquals(wallet.lowercase(), simulated.firstValue.from.lowercase())
        assertEquals(usdc.lowercase(), simulated.firstValue.to.lowercase())
        assertEquals(transfer, simulated.firstValue.data)
    }

    // What the wallet must hold here is 532,184,958,356 wei; the call costs 381,043,958,356
    // (62,976 gas at the network's 6,000,000, plus the L1 fee): 1.40 times, inside 1.5.

    @Test
    fun `a gas limit far over what the call uses is refused`() {
        refused(fund(limit = 190_000), "costs about")
    }

    @Test
    fun `a maximum fee far over the network's price is refused`() {
        refused(fund(fee = 13_000_000), "costs about")
    }

    @Test
    fun `a little over on each number is over on the sum - 1_3 times the gas at 1_3 times the price is refused`() {
        refused(fund(limit = 81_869, fee = 7_800_000), "costs about")
    }

    @Test
    fun `a fee over the most that may be bid per gas is refused, whatever the wallet holds`() {
        walletHolds(1_000_000_000_000_000)

        refused(fund(fee = 60_000_000), "Gas price too high")
        verify(web3j, never()).ethEstimateGas(any())
    }

    @Test
    fun `a call that would cost more than any one transaction may is refused`() {
        simulationUses(1_809_026)

        refused(fund(limit = 2_000_000, fee = 40_000_000), "Transaction cost too high")
    }

    @Test
    fun `there are three limits and no others`() {
        val limits = GasProperties::class.java.declaredFields.map { it.name }.filter { it.startsWith("max") }.sorted()

        assertEquals(listOf("maxGasCostWei", "maxGasPriceWei", "maxOverSimulatedCost"), limits)
    }

    @Test
    fun `until a maximum gas price is set nothing is sponsored`() {
        assertEquals(0L, GasProperties().maxGasPriceWei)
        assertEquals(1.5, GasProperties().maxOverSimulatedCost)
    }

    @Test
    fun `a call that would fail is not funded`() {
        val estimate = requestOf(EthEstimateGas().apply { error = Response.Error(3, "execution reverted: ERC20: transfer amount exceeds balance") })
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimate)

        refused(fund(), "would fail")
    }

    @Test
    fun `a call that cannot be simulated is not funded`() {
        whenever(web3j.ethEstimateGas(any())).thenThrow(RuntimeException("node unreachable"))

        refused(fund(), "could not be simulated")
    }

    @Test
    fun `a wallet that already holds what it must is sent nothing, and nothing is simulated`() {
        walletHolds(75_571L * 7_000_000L + 3_187_958_356L)
        val result = fund()

        assertTrue(result.success, result.error)
        assertNull(result.transactionHash)
        verify(web3j, never()).ethEstimateGas(any())
    }

    @Test
    fun `no oracle is assumed - the default is none`() {
        assertEquals("", GasProperties().l1FeeOracleAddress)
    }
}
