package org.multipaz.transit.backend

import java.net.Socket
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.multipaz.rpc.client.RpcAuthorizedServerClient
import org.multipaz.rpc.handler.RpcAuthClientSession
import org.multipaz.rpc.handler.RpcExceptionMap
import org.multipaz.rpc.handler.RpcNotifier

/**
 * Integration smoke test against a locally running Utopia Registry (System of
 * Record) on port 8004.
 *
 * Drives a real `createTransaction` RPC through this backend's local
 * [PaymentProcessor] contract copy to the registry's `payment` endpoint. This proves
 * the wire format (CBOR field-name serialization + explicit endpoint/method strings)
 * and the payment-processor key authentication work against the server-side
 * implementation, without needing the wallet app or a device.
 *
 * Skips (rather than fails) when no registry is listening, so unit-test runs and CI
 * without a local registry stay green. Start one with, in the `multipaz-utopia`
 * checkout:
 *
 * ```
 * ./gradlew :organizations:registry:backend:run
 * ```
 */
class RegistryPaymentSmokeTest {
    private fun registryAvailable(): Boolean = try {
        Socket("localhost", 8004).use { it.isConnected }
    } catch (_: Exception) {
        false
    }

    @Test
    fun createTransactionRoundTrip() {
        Assume.assumeTrue("local Utopia Registry on :8004 required", registryAvailable())
        val config = ServerConfig(
            arrayOf(
                "-param", "database_engine=ephemeral",
                "-param", "base_url=http://localhost:8011",
                "-param", "records_server_url=http://localhost:8004",
            )
        )
        runBlocking {
            val env = AppEnvironment.create(config).await()
            withContext(env) {
                val dispatcher = RpcAuthorizedServerClient.connect(
                    exceptionMap = RpcExceptionMap.Builder().build(),
                    rpcEndpointUrl = "${config.getValue("records_server_url")}/rpc",
                    callingServerUrl = backendBaseUrl(),
                    signingKey = paymentProcessorIdentity(config),
                )
                withContext(RpcAuthClientSession()) {
                    val result = PaymentProcessorStub("payment", dispatcher, RpcNotifier.SILENT)
                        .createTransaction(
                            PaymentTransactionRequest(
                                payeeAccount = "30000001",
                                amount = 4.5,
                                currency = "USD",
                                description = "registry smoke test"
                            )
                        )
                    assertNotNull("transactionId", result.transactionId)
                    assertTrue("payeeName", result.payeeName.isNotEmpty())
                    assertNotNull("nonce", result.nonce)
                }
            }
        }
    }
}
