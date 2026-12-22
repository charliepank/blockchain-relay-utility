package com.utility.chainservice

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGasPrice
import org.web3j.protocol.core.methods.response.EthGetBalance
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthSendTransaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.gas.StaticGasProvider
import org.web3j.utils.Numeric
import java.math.BigInteger

/**
 * What a signed transaction must be before this library tops its wallet up and forwards it.
 *
 * On 2026-12-22 a caller of gas-payer-service handed over plain ETH transfers from a wallet
 * that held almost nothing. The top-up was sized as gas PLUS the transaction's own value, so
 * each one paid the sender whatever it was sending, and the funding wallet was emptied in nine
 * minutes. The callers have since been fixed; these are the same rules held here, where the
 * money leaves, whoever the caller is:
 *
 *   1. a transaction that sends native tokens is never sponsored;
 *   2. before a wallet is topped up the transaction is simulated from its own sender, and is
 *      refused if it would fail or asks for far more gas than it uses (unused gas stays in the
 *      wallet);
 *   3. the caller's expected gas limit, when it gives one, is enforced.
 */
@DisplayName("A signed transaction is sponsored only for its gas, and only when it would work")
class SponsoredTransactionChecksTest {

    private val web3j: Web3j = mock()
    private val user = Credentials.create("0x" + "11".repeat(32))
    private val contract = "0x9a4264B3173FA692bDd159cB226e4ae491e2989c"
    private val gasPrice = BigInteger.valueOf(8_000_000)
    private val forwardedHash = "0x" + "cd".repeat(32)

    private val service = BlockchainRelayService(
        web3j,
        StaticGasProvider(gasPrice, BigInteger.valueOf(100_000L)),
        8453L,
        BlockchainProperties().apply {
            relayer = RelayerProperties(gasPayerContractAddress = "0x1234567890123456789012345678901234567890")
            gas = GasProperties(maxGasCostWei = 73_000_000_000_000)
            receipt = ReceiptProperties(pollingIntervalMs = 1, pollingAttempts = 3)
        },
        null
    )

    private fun <T : Response<*>> requestOf(response: T): Request<*, T> {
        val request = mock<Request<*, T>>()
        doReturn(response).whenever(request).send()
        return request
    }

    @BeforeEach
    fun chain() {
        val price = requestOf(EthGasPrice().apply { result = Numeric.encodeQuantity(this@SponsoredTransactionChecksTest.gasPrice) })
        whenever(web3j.ethGasPrice()).thenReturn(price)
        val sent = requestOf(EthSendTransaction().apply { result = forwardedHash })
        whenever(web3j.ethSendRawTransaction(any())).thenReturn(sent)
        val receipt = requestOf(EthGetTransactionReceipt().apply { result = TransactionReceipt().apply { status = "0x1" } })
        whenever(web3j.ethGetTransactionReceipt(any())).thenReturn(receipt)
    }

    private fun walletHolds(wei: BigInteger) {
        val balance = requestOf(EthGetBalance().apply { result = Numeric.encodeQuantity(wei) })
        whenever(web3j.ethGetBalance(any(), anyOrNull())).thenReturn(balance)
    }

    private fun simulationUses(gas: Long) {
        val estimate = requestOf(EthEstimateGas().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(gas)) })
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimate)
    }

    private fun simulationReverts(reason: String) {
        val estimate = requestOf(EthEstimateGas().apply { error = Response.Error(3, reason) })
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimate)
    }

    private val CALL = Hash.sha3String("claimFunds()").substring(0, 10)

    private fun signed(to: String = contract, data: String = CALL, value: BigInteger = BigInteger.ZERO, gasLimit: Long = 60_000): String =
        Numeric.toHexString(
            TransactionEncoder.signMessage(
                RawTransaction.createTransaction(BigInteger.ONE, gasPrice, BigInteger.valueOf(gasLimit), to, value, data), 8453L, user
            )
        )

    private fun relay(hex: String, expectedGasLimit: BigInteger = BigInteger.ZERO) = runBlocking {
        // No client credentials: a top-up, if one is reached, fails for want of a wallet and
        // says so, which is how these tests tell "refused before funding" from "went to fund".
        service.processTransactionWithGasTransfer(user.address, hex, "claimFunds", expectedGasLimit, null)
    }

    private fun nothingSent() = verify(web3j, never()).ethSendRawTransaction(any())

    // --- 1. value ---

    @Test
    fun `a transfer of native tokens from a wallet with nothing is refused, and nothing is sent`() {
        walletHolds(BigInteger.ZERO)
        val result = relay(signed(to = "0x00000000000000000000000000000000000000Aa", data = "0x", value = BigInteger.TEN.pow(15), gasLimit = 21_000))

        assertFalse(result.success)
        assertTrue(result.error!!.contains("sends"), result.error)
        nothingSent()
        verify(web3j, never()).ethGetBalance(any(), anyOrNull())
    }

    @Test
    fun `a contract call that also carries a value is refused even from a wallet that could pay`() {
        walletHolds(BigInteger.TEN.pow(18))
        val result = relay(signed(value = BigInteger.ONE))

        assertFalse(result.success)
        assertTrue(result.error!!.contains("sends"), result.error)
        nothingSent()
    }

    // --- 2. simulation, before any top-up ---

    @Test
    fun `a wallet that needs gas for a call that would fail is not topped up`() {
        walletHolds(BigInteger.ZERO)
        simulationReverts("execution reverted: not the seller")
        val result = relay(signed())

        assertFalse(result.success)
        assertTrue(result.error!!.contains("would fail"), result.error)
        assertTrue(result.error!!.contains("not the seller"), result.error)
        nothingSent()
    }

    @Test
    fun `a wallet that needs gas for a call asking far more gas than it uses is not topped up`() {
        walletHolds(BigInteger.ZERO)
        simulationUses(30_000)
        val result = relay(signed(gasLimit = 900_000))

        assertFalse(result.success)
        assertTrue(result.error!!.contains("900000"), result.error)
        assertTrue(result.error!!.contains("30000"), result.error)
        nothingSent()
    }

    @Test
    fun `a wallet that needs gas is not topped up when the call cannot be simulated`() {
        walletHolds(BigInteger.ZERO)
        whenever(web3j.ethEstimateGas(any())).thenThrow(RuntimeException("connection reset"))
        val result = relay(signed())

        assertFalse(result.success)
        assertTrue(result.error!!.contains("could not be simulated"), result.error)
        nothingSent()
    }

    @Test
    fun `the call is simulated from the wallet that signed it, with no value`() {
        walletHolds(BigInteger.ZERO)
        simulationUses(50_000)
        relay(signed())

        val asked = argumentCaptor<Transaction>()
        verify(web3j).ethEstimateGas(asked.capture())
        assertEquals(user.address.lowercase(), asked.firstValue.from.lowercase())
        assertEquals(contract.lowercase(), asked.firstValue.to.lowercase())
        assertEquals(CALL, asked.firstValue.data)
        assertTrue(asked.firstValue.value == null || asked.firstValue.value == "0x0", asked.firstValue.value)
    }

    @Test
    fun `a wallet that needs gas for a call that works and asks a fair amount goes on to be topped up`() {
        walletHolds(BigInteger.ZERO)
        simulationUses(50_000)
        val result = relay(signed(gasLimit = 60_000))

        // It got as far as the top-up, which fails here only because this test has no funding wallet.
        assertFalse(result.success)
        assertTrue(result.error!!.contains("credentials"), result.error)
    }

    @Test
    fun `a wallet that already holds the gas is forwarded without being simulated`() {
        walletHolds(BigInteger.TEN.pow(18))
        val result = relay(signed())

        assertTrue(result.success, result.error)
        assertEquals(forwardedHash, result.transactionHash)
        verify(web3j, never()).ethEstimateGas(any())
    }

    // --- 3. the caller's expected gas limit ---

    @Test
    fun `a transaction asking for more gas than the caller expects is refused`() {
        walletHolds(BigInteger.TEN.pow(18))
        val result = relay(signed(gasLimit = 200_000), expectedGasLimit = BigInteger.valueOf(100_000))

        assertFalse(result.success)
        assertTrue(result.error!!.contains("Gas limit exceeds expected"), result.error)
        nothingSent()
    }

    @Test
    fun `naming a large expectation does not lift the configured maximum gas limit`() {
        walletHolds(BigInteger.TEN.pow(18))
        val result = relay(signed(gasLimit = 1_500_000), expectedGasLimit = BigInteger.valueOf(5_000_000))

        assertFalse(result.success)
        nothingSent()
    }

    @Test
    fun `naming an expectation does not lift the maximum total cost`() {
        walletHolds(BigInteger.TEN.pow(18))
        // 900,000 gas at 100 gwei is 9e16 wei, far over the 7.3e13 maximum, though within the limit.
        val busyNetwork = requestOf(EthGasPrice().apply { result = "0x174876e800" })
        whenever(web3j.ethGasPrice()).thenReturn(busyNetwork)
        val dear = Numeric.toHexString(
            TransactionEncoder.signMessage(
                RawTransaction.createTransaction(BigInteger.ONE, BigInteger.TEN.pow(11), BigInteger.valueOf(900_000), contract, BigInteger.ZERO, CALL), 8453L, user
            )
        )
        val result = relay(dear, expectedGasLimit = BigInteger.valueOf(900_000))

        assertFalse(result.success)
        assertTrue(result.error!!.contains("cost too high"), result.error)
        nothingSent()
    }

    @Test
    fun `a transaction within the gas the caller expects is forwarded`() {
        walletHolds(BigInteger.TEN.pow(18))
        val result = relay(signed(gasLimit = 110_000), expectedGasLimit = BigInteger.valueOf(100_000))

        assertTrue(result.success, result.error)
    }
}
