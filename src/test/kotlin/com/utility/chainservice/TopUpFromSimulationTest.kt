package com.utility.chainservice

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.web3j.crypto.Credentials
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGasPrice
import org.web3j.protocol.core.methods.response.EthGetBalance
import org.web3j.tx.gas.StaticGasProvider
import org.web3j.utils.Numeric
import java.math.BigInteger

/**
 * A top-up is measured against what the call COSTS: the gas a simulation of it uses, at the
 * network's gas price. It was measured only against what the transaction SIGNED for.
 *
 * On 2026-12-22 at 09:50 UTC, minutes after the value and simulation rules went live, a wallet
 * signed a call that uses 21,220 gas for 40,000 gas at twice the network's price. Each figure
 * was inside its own limit, the wallet was topped up for the product of the two, and it kept
 * what it did not burn. A wallet must hold limit x price for the chain to take its transaction,
 * so the top-up cannot be made smaller than the transaction signs for; what can be done is to
 * refuse a transaction whose top-up is out of proportion to its real cost.
 */
@DisplayName("A top-up is held to what a simulation says the call costs")
class TopUpFromSimulationTest {

    private val web3j: Web3j = mock()
    private val user = Credentials.create("0x" + "11".repeat(32))
    private val contract = "0x9a4264B3173FA692bDd159cB226e4ae491e2989c"
    private val networkPrice = 8_000_000L

    private val service = BlockchainRelayService(
        web3j,
        StaticGasProvider(BigInteger.valueOf(networkPrice), BigInteger.valueOf(100_000L)),
        8453L,
        BlockchainProperties().apply {
            relayer = RelayerProperties(gasPayerContractAddress = "0x1234567890123456789012345678901234567890")
            // Production's own figures, so each transaction below passes every older limit.
            gas = GasProperties(priceMultiplier = 1.1, maxGasLimit = 2_000_000, maxGasCostWei = 73_000_000_000_000, maxGasPriceMultiplier = 5.0)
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
        val price = requestOf(EthGasPrice().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(networkPrice)) })
        whenever(web3j.ethGasPrice()).thenReturn(price)
    }

    private fun walletHolds(wei: Long) {
        val balance = requestOf(EthGetBalance().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(wei)) })
        whenever(web3j.ethGetBalance(any(), anyOrNull())).thenReturn(balance)
    }

    private fun simulationUses(gas: Long) {
        val estimate = requestOf(EthEstimateGas().apply { result = Numeric.encodeQuantity(BigInteger.valueOf(gas)) })
        whenever(web3j.ethEstimateGas(any())).thenReturn(estimate)
    }

    private fun relay(gasLimit: Long, signedPrice: Long) = runBlocking {
        val hex = Numeric.toHexString(
            TransactionEncoder.signMessage(
                RawTransaction.createTransaction(BigInteger.ONE, BigInteger.valueOf(signedPrice), BigInteger.valueOf(gasLimit), contract, BigInteger.ZERO, "0x12345678"),
                8453L, user
            )
        )
        // No client credentials: a top-up, if one is reached, fails for want of a wallet and
        // says so, which is how these tests tell "refused" from "went on to be topped up".
        service.processTransactionWithGasTransfer(user.address, hex, "transferToken", BigInteger.ZERO, null)
    }

    @Test
    fun `the transaction of 09h50 is refused - under twice the gas, twice the price, five times the cost`() {
        walletHolds(0)
        simulationUses(21_220)
        val result = relay(gasLimit = 40_000, signedPrice = networkPrice * 5 / 2)

        assertFalse(result.success)
        assertTrue(result.error!!.startsWith("Not sponsored"), result.error)
        assertTrue(result.error!!.contains("costs about"), result.error)
        verify(web3j, never()).ethSendRawTransaction(any())
    }

    @Test
    fun `a fair gas limit signed at several times the network's price is refused`() {
        walletHolds(0)
        simulationUses(50_000)
        val result = relay(gasLimit = 60_000, signedPrice = networkPrice * 4)

        assertFalse(result.success)
        assertTrue(result.error!!.contains("costs about"), result.error)
    }

    @Test
    fun `a call signed with an ordinary margin on gas and on price goes on to be topped up`() {
        walletHolds(0)
        simulationUses(50_000)
        // 1.3 times the gas at 1.5 times the price: what a careful wallet signs.
        val result = relay(gasLimit = 65_000, signedPrice = networkPrice * 3 / 2)

        assertFalse(result.success)
        assertTrue(result.error!!.contains("credentials"), result.error)
    }

    @Test
    fun `it is the top-up that is measured - a wallet short by a little is topped up whatever price it signed`() {
        // Needs 60,000 x 32,000,000 x 1.1 = 2,112,000,000,000 and holds all but 100,000,000,000.
        walletHolds(2_012_000_000_000)
        simulationUses(50_000)
        val result = relay(gasLimit = 60_000, signedPrice = networkPrice * 4)

        assertFalse(result.success)
        assertTrue(result.error!!.contains("credentials"), result.error)
    }

    @Test
    fun `the proportion is a setting`() {
        assertTrue(GasProperties().maxTopUpOverSimulatedCost == 3.0)
    }
}
