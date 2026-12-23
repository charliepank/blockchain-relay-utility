package com.utility.chainservice

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.http.HttpService
import org.web3j.tx.gas.ContractGasProvider
import org.web3j.tx.gas.DefaultGasProvider
import java.math.BigInteger

@ConfigurationProperties(prefix = "blockchain")
data class BlockchainProperties(
    var rpcUrl: String = "",
    var chainId: Long = 43113,
    var relayer: RelayerProperties = RelayerProperties(),
    var gas: GasProperties = GasProperties(),
    var receipt: ReceiptProperties = ReceiptProperties()
)

/**
 * How this library waits for the receipt of a transaction it sends itself (the gas payer
 * contract's fundAndRelay). web3j's own default polls every 15s, far slower than Base's ~2s blocks.
 * Total wait before giving up is pollingIntervalMs * pollingAttempts (default 1s x 120 = 2 min).
 */
data class ReceiptProperties(
    var pollingIntervalMs: Long = 1000,  // blockchain.receipt.polling-interval-ms
    var pollingAttempts: Int = 120       // blockchain.receipt.polling-attempts
)

data class RelayerProperties(
    var gasPayerContractAddress: String = ""  // Gas payer contract address for fee collection
)

data class GasProperties(
    // What the RELAYER bids for its own transactions (a top-up it sends), as a multiple of the
    // network's gas price. It is never applied to what a wallet is sent.
    var priceMultiplier: Double = 1.2,
    var minimumGasPriceWei: Long = 6,   // Default: 6 wei minimum
    // THE THREE LIMITS ON WHAT IS SPONSORED. There are no others.
    //  1. The most a sponsored transaction may bid per gas, in wei. Zero until it is set:
    //     a figure only means something on one chain, so there is no default that sponsors.
    var maxGasPriceWei: Long = 0,
    //  2. The most a sponsored transaction may cost in all (its gas limit at its bid), in wei.
    var maxGasCostWei: Long = 540_000_000,
    //  3. A wallet is topped up only if what it must hold for the transaction is at most this
    //     many times what the call costs: the gas a simulation of it uses at the network's gas
    //     price, plus the L1 fee. One figure for gas limit and fee TOGETHER, and the only
    //     headroom there is.
    var maxOverSimulatedCost: Double = 1.5,

    // The funding wallet's own top-up transaction (fundAndRelay) is signed for this many times
    // the gas a simulation of it uses. A chain takes a transaction only from a wallet holding
    // limit x price + value, so web3j's default limit of 9,000,000 stopped a funding wallet
    // that held enough for hundreds of top-ups from sending one (2026-12-22).
    // A top-up whose simulation fails, or cannot be run, is not sent.
    var topUpGasLimitOverEstimate: Double = 1.5,
    // The contract that quotes a transaction's L1 data fee (an OP Stack chain's GasPriceOracle,
    // 0x420000000000000000000000000000000000000F on Base). A wallet funded for a call it has
    // not yet signed (fundForCall) is sent that fee on top of its gas. Blank where the chain
    // charges none.
    var l1FeeOracleAddress: String = ""
)


@ConfigurationProperties(prefix = "security")
data class SecurityProperties(
    var configPath: String = "./config/security-config.json",
    var enabled: Boolean = true
)

@Configuration
@EnableConfigurationProperties(BlockchainProperties::class, SecurityProperties::class)
@ComponentScan(basePackages = ["com.utility.chainservice"])
class UtilityAutoConfiguration(
    private val blockchainProperties: BlockchainProperties,
    private val securityProperties: SecurityProperties
) {
    
    @jakarta.annotation.PostConstruct
    fun logConfiguration() {
        println("GAS CONFIGURATION DEBUG:")
        println("  maxGasPriceWei: ${blockchainProperties.gas.maxGasPriceWei}")
        println("  maxOverSimulatedCost: ${blockchainProperties.gas.maxOverSimulatedCost}")
        println("  maxGasCostWei: ${blockchainProperties.gas.maxGasCostWei}")
    }

    @Bean("web3j")
    @ConditionalOnMissingBean
    fun web3j(): Web3j {
        require(blockchainProperties.rpcUrl.isNotBlank()) { "RPC_URL is required" }
        return Web3j.build(HttpService(blockchainProperties.rpcUrl))
    }

    @jakarta.annotation.PostConstruct
    fun validateConfiguration() {
        // Validate gas payer contract address
        val gasPayerContract = blockchainProperties.relayer.gasPayerContractAddress
        require(gasPayerContract.isNotBlank()) { "GAS_PAYER_CONTRACT_ADDRESS is required" }
        require(gasPayerContract.startsWith("0x") && gasPayerContract.length == 42) {
            "GAS_PAYER_CONTRACT_ADDRESS must be a valid Ethereum address (0x + 40 hex chars)"
        }
    }

    @Bean("chainId")
    fun chainId(web3j: Web3j): Long {
        return try {
            val chainIdResponse = web3j.ethChainId().send()
            if (chainIdResponse.hasError()) {
                blockchainProperties.chainId
            } else {
                chainIdResponse.chainId.toLong()
            }
        } catch (e: Exception) {
            blockchainProperties.chainId
        }
    }

    @Bean("gasProvider")
    @ConditionalOnMissingBean
    fun gasProvider(web3j: Web3j): ContractGasProvider {
        return object : ContractGasProvider {
            override fun getGasPrice(contractFunc: String?): BigInteger {
                return try {
                    val networkGasPrice = web3j.ethGasPrice().send().gasPrice
                    val multipliedPrice = networkGasPrice.multiply(
                        BigInteger.valueOf((blockchainProperties.gas.priceMultiplier * 100).toLong())
                    ).divide(BigInteger.valueOf(100))
                    
                    val minimumPrice = BigInteger.valueOf(blockchainProperties.gas.minimumGasPriceWei)
                    maxOf(multipliedPrice, minimumPrice)
                } catch (e: Exception) {
                    BigInteger.valueOf(blockchainProperties.gas.minimumGasPriceWei)
                }
            }

            override fun getGasPrice(): BigInteger = getGasPrice(null)
            override fun getGasLimit(contractFunc: String?): BigInteger = DefaultGasProvider.GAS_LIMIT
            override fun getGasLimit(): BigInteger = getGasLimit(null)
        }
    }


    @Bean
    @ConditionalOnMissingBean
    fun securityConfigurationService(): com.utility.chainservice.security.SecurityConfigurationService {
        return com.utility.chainservice.security.SecurityConfigurationService(
            securityConfigPath = securityProperties.configPath
        )
    }
}
