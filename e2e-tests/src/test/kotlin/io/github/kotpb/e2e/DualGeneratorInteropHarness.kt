package io.github.kotpb.e2e

import com.example.dual_generator_interop.InteropRequest
import com.example.dual_generator_interop.InteropResponse
import com.example.dual_generator_interop.LocalOuter
import com.example.dual_generator_shared.SharedTypesProto
import com.google.protobuf.Empty
import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientInterceptor
import io.grpc.Metadata
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.kotlin.AbstractCoroutineStub
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.seconds
import com.example.dual_generator_interop.InteropServiceGrpcKt as UpstreamInteropServiceGrpcKt
import com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt as KotpbInteropServiceGrpcKt
import com.example.dual_generator_interop.kotpb_lite.InteropServiceGrpcKt as KotpbLiteInteropServiceGrpcKt

enum class Generator { KOTPB, KOTPB_LITE, UPSTREAM }

data class GeneratorPairing(
    val client: Generator,
    val server: Generator,
) {
    override fun toString(): String = "$client client -> $server server"
}

internal data class RigConfig(
    val behavior: InteropServerBehavior? = InteropServerBehavior(),
    val serverInterceptors: List<ServerInterceptor> = emptyList(),
    val serverCoroutineContext: CoroutineContext = EmptyCoroutineContext,
    val executor: Executor? = null,
)

internal object InteropHarness {
    const val TERMINATION_SECONDS = 5L
    val TIMEOUT = 5.seconds
    val ERR_TRAILER_KEY: Metadata.Key<String> =
        Metadata.Key.of("x-interop-error-detail", Metadata.ASCII_STRING_MARSHALLER)

    fun ExecutorService.shutdownAndAwait() {
        shutdownNow()
        check(awaitTermination(TERMINATION_SECONDS, TimeUnit.SECONDS)) {
            "Executor did not terminate within ${TERMINATION_SECONDS}s"
        }
    }

    fun standardPairings(): List<GeneratorPairing> = listOf(
        GeneratorPairing(Generator.KOTPB, Generator.UPSTREAM),
        GeneratorPairing(Generator.UPSTREAM, Generator.KOTPB),
        GeneratorPairing(Generator.KOTPB, Generator.KOTPB),
    )

    fun litePairings(): List<GeneratorPairing> = listOf(
        GeneratorPairing(Generator.KOTPB_LITE, Generator.UPSTREAM),
        GeneratorPairing(Generator.UPSTREAM, Generator.KOTPB_LITE),
    )

    fun request(payload: String, count: Int = 0): InteropRequest =
        InteropRequest.newBuilder().setPayload(payload).setCount(count).build()

    fun response(payload: String, index: Int = 0): InteropResponse =
        InteropResponse.newBuilder().setPayload(payload).setIndex(index).build()

    fun trailerMetadata(detail: String): Metadata =
        Metadata().apply { put(ERR_TRAILER_KEY, detail) }

    suspend fun assertRpcStatus(
        expectedCode: Status.Code,
        expectedDescription: String? = null,
        expectedTrailer: String? = null,
        call: suspend () -> Any?,
    ) {
        val ex = assertThrows<StatusException> { call() }
        assertThat(ex.status.code).isEqualTo(expectedCode)
        if (expectedDescription != null) {
            assertThat(ex.status.description).isEqualTo(expectedDescription)
        }
        if (expectedTrailer != null) {
            assertThat(ex.trailers).isNotNull()
            assertThat(ex.trailers?.get(ERR_TRAILER_KEY)).isEqualTo(expectedTrailer)
        }
    }

    suspend fun assertUnimplemented(methodName: String, call: suspend () -> Any?) {
        assertRpcStatus(
            Status.Code.UNIMPLEMENTED,
            "Method ${KotpbInteropServiceGrpcKt.SERVICE_NAME}.$methodName is unimplemented",
            call = call,
        )
    }

    suspend fun assertAllShapesUnimplemented(client: InteropClient) {
        assertUnimplemented("Unary") { client.unary(request("u")) }
        assertUnimplemented("ServerStream") { client.serverStream(request("ss")).toList() }
        assertUnimplemented("ClientStream") { client.clientStream(flowOf(request("cs"))) }
        assertUnimplemented("BidiStream") { client.bidiStream(flowOf(request("bs"))).toList() }
    }

    suspend fun <T> withChannel(
        vararg services: BindableService,
        executor: Executor? = null,
        block: suspend (Channel) -> T,
    ): T = withChannel(services.map { it.bindService() }, executor, block)

    suspend fun <T> withChannel(
        services: List<ServerServiceDefinition>,
        executor: Executor? = null,
        block: suspend (Channel) -> T,
    ): T {
        val name = InProcessServerBuilder.generateName()
        val serverBuilder = InProcessServerBuilder.forName(name)
        services.forEach { serverBuilder.addService(it) }
        val channelBuilder = InProcessChannelBuilder.forName(name)
        if (executor == null) {
            serverBuilder.directExecutor()
            channelBuilder.directExecutor()
        } else {
            serverBuilder.executor(executor)
            channelBuilder.executor(executor)
        }
        val server = serverBuilder.build().start()
        val channel = channelBuilder.build()
        try {
            return block(channel)
        } finally {
            channel.shutdownNow()
            server.shutdownNow()
            check(channel.awaitTermination(TERMINATION_SECONDS, TimeUnit.SECONDS)) {
                "Channel did not terminate within ${TERMINATION_SECONDS}s"
            }
            check(server.awaitTermination(TERMINATION_SECONDS, TimeUnit.SECONDS)) {
                "Server did not terminate within ${TERMINATION_SECONDS}s"
            }
        }
    }

    suspend fun <T> withInteropRig(
        pairing: GeneratorPairing,
        behavior: InteropServerBehavior? = InteropServerBehavior(),
        block: suspend (InteropClient) -> T,
    ): T = withInteropRig(pairing, RigConfig(behavior = behavior), block)

    suspend fun <T> withInteropRig(
        pairing: GeneratorPairing,
        config: RigConfig,
        block: suspend (InteropClient) -> T,
    ): T {
        val service = createServer(pairing.server, config.behavior, config.serverCoroutineContext)
        val definition = ServerInterceptors.intercept(service, config.serverInterceptors)
        return withChannel(listOf(definition), config.executor) { channel ->
            block(createClient(pairing.client, channel))
        }
    }

    @JvmStatic
    fun defaultServer(generator: Generator): BindableService =
        createServer(generator, InteropServerBehavior(), EmptyCoroutineContext)

    private fun createServer(
        generator: Generator,
        behavior: InteropServerBehavior?,
        coroutineContext: CoroutineContext,
    ): BindableService = when (generator) {
        Generator.KOTPB ->
            if (behavior == null) {
                object : KotpbInteropServiceGrpcKt.InteropServiceCoroutineImplBase(coroutineContext) {}
            } else {
                KotpbInteropServer(behavior, coroutineContext)
            }
        Generator.KOTPB_LITE -> {
            val required = requireNotNull(behavior) {
                "KOTPB_LITE uses abstract_server_methods and cannot be instantiated without behavior"
            }
            KotpbLiteInteropServer(required, coroutineContext)
        }
        Generator.UPSTREAM ->
            if (behavior == null) {
                object : UpstreamInteropServiceGrpcKt.InteropServiceCoroutineImplBase(coroutineContext) {}
            } else {
                UpstreamInteropServer(behavior, coroutineContext)
            }
    }

    private fun createClient(generator: Generator, channel: Channel): InteropClient = when (generator) {
        Generator.KOTPB -> KotpbClientAdapter(KotpbInteropServiceGrpcKt.InteropServiceCoroutineStub(channel))
        Generator.KOTPB_LITE ->
            KotpbLiteClientAdapter(KotpbLiteInteropServiceGrpcKt.InteropServiceCoroutineStub(channel))
        Generator.UPSTREAM ->
            UpstreamClientAdapter(UpstreamInteropServiceGrpcKt.InteropServiceCoroutineStub(channel))
    }
}

internal interface InteropClient {
    suspend fun unary(request: InteropRequest, headers: Metadata = Metadata()): InteropResponse
    suspend fun safeUnary(request: InteropRequest, headers: Metadata = Metadata()): InteropResponse
    suspend fun idempotentUnary(request: InteropRequest, headers: Metadata = Metadata()): InteropResponse
    fun serverStream(request: InteropRequest, headers: Metadata = Metadata()): Flow<InteropResponse>
    suspend fun clientStream(requests: Flow<InteropRequest>, headers: Metadata = Metadata()): InteropResponse
    fun bidiStream(requests: Flow<InteropRequest>, headers: Metadata = Metadata()): Flow<InteropResponse>
    suspend fun crossFileNested(
        request: SharedTypesProto.NestedScope.InnerPayload,
        headers: Metadata = Metadata(),
    ): LocalOuter.LocalInner

    suspend fun emptyPing(request: Empty, headers: Metadata = Metadata()): SharedTypesProto.SharedEnvelope
    suspend fun legacyUnary(request: InteropRequest, headers: Metadata = Metadata()): InteropResponse
    fun withInterceptors(vararg interceptors: ClientInterceptor): InteropClient
    fun <V> withOption(key: CallOptions.Key<V>, value: V): InteropClient
    fun withDeadlineAfter(duration: Long, unit: TimeUnit): InteropClient
}

private abstract class BaseClientAdapter<S : AbstractCoroutineStub<S>>(
    protected val stub: S,
    private val wrap: (S) -> InteropClient,
) : InteropClient {
    override fun withInterceptors(vararg interceptors: ClientInterceptor): InteropClient =
        wrap(stub.withInterceptors(*interceptors))

    override fun <V> withOption(key: CallOptions.Key<V>, value: V): InteropClient =
        wrap(stub.withOption(key, value))

    override fun withDeadlineAfter(duration: Long, unit: TimeUnit): InteropClient =
        wrap(stub.withDeadlineAfter(duration, unit))
}

private class KotpbClientAdapter(
    stub: KotpbInteropServiceGrpcKt.InteropServiceCoroutineStub,
) : BaseClientAdapter<KotpbInteropServiceGrpcKt.InteropServiceCoroutineStub>(stub, ::KotpbClientAdapter) {
    override suspend fun unary(request: InteropRequest, headers: Metadata) = stub.unary(request, headers)
    override suspend fun safeUnary(request: InteropRequest, headers: Metadata) = stub.safeUnary(request, headers)
    override suspend fun idempotentUnary(request: InteropRequest, headers: Metadata) =
        stub.idempotentUnary(request, headers)

    override fun serverStream(request: InteropRequest, headers: Metadata) = stub.serverStream(request, headers)
    override suspend fun clientStream(requests: Flow<InteropRequest>, headers: Metadata) =
        stub.clientStream(requests, headers)

    override fun bidiStream(requests: Flow<InteropRequest>, headers: Metadata) = stub.bidiStream(requests, headers)
    override suspend fun crossFileNested(
        request: SharedTypesProto.NestedScope.InnerPayload,
        headers: Metadata,
    ) = stub.crossFileNested(request, headers)

    override suspend fun emptyPing(request: Empty, headers: Metadata) = stub.emptyPing(request, headers)

    @Suppress("DEPRECATION")
    override suspend fun legacyUnary(request: InteropRequest, headers: Metadata) = stub.legacyUnary(request, headers)
}

private class KotpbLiteClientAdapter(
    stub: KotpbLiteInteropServiceGrpcKt.InteropServiceCoroutineStub,
) : BaseClientAdapter<KotpbLiteInteropServiceGrpcKt.InteropServiceCoroutineStub>(stub, ::KotpbLiteClientAdapter) {
    override suspend fun unary(request: InteropRequest, headers: Metadata) = stub.unary(request, headers)
    override suspend fun safeUnary(request: InteropRequest, headers: Metadata) = stub.safeUnary(request, headers)
    override suspend fun idempotentUnary(request: InteropRequest, headers: Metadata) =
        stub.idempotentUnary(request, headers)

    override fun serverStream(request: InteropRequest, headers: Metadata) = stub.serverStream(request, headers)
    override suspend fun clientStream(requests: Flow<InteropRequest>, headers: Metadata) =
        stub.clientStream(requests, headers)

    override fun bidiStream(requests: Flow<InteropRequest>, headers: Metadata) = stub.bidiStream(requests, headers)
    override suspend fun crossFileNested(
        request: SharedTypesProto.NestedScope.InnerPayload,
        headers: Metadata,
    ) = stub.crossFileNested(request, headers)

    override suspend fun emptyPing(request: Empty, headers: Metadata) = stub.emptyPing(request, headers)

    @Suppress("DEPRECATION")
    override suspend fun legacyUnary(request: InteropRequest, headers: Metadata) = stub.legacyUnary(request, headers)
}

private class UpstreamClientAdapter(
    stub: UpstreamInteropServiceGrpcKt.InteropServiceCoroutineStub,
) : BaseClientAdapter<UpstreamInteropServiceGrpcKt.InteropServiceCoroutineStub>(stub, ::UpstreamClientAdapter) {
    override suspend fun unary(request: InteropRequest, headers: Metadata) = stub.unary(request, headers)
    override suspend fun safeUnary(request: InteropRequest, headers: Metadata) = stub.safeUnary(request, headers)
    override suspend fun idempotentUnary(request: InteropRequest, headers: Metadata) =
        stub.idempotentUnary(request, headers)

    override fun serverStream(request: InteropRequest, headers: Metadata) = stub.serverStream(request, headers)
    override suspend fun clientStream(requests: Flow<InteropRequest>, headers: Metadata) =
        stub.clientStream(requests, headers)

    override fun bidiStream(requests: Flow<InteropRequest>, headers: Metadata) = stub.bidiStream(requests, headers)
    override suspend fun crossFileNested(
        request: SharedTypesProto.NestedScope.InnerPayload,
        headers: Metadata,
    ) = stub.crossFileNested(request, headers)

    override suspend fun emptyPing(request: Empty, headers: Metadata) = stub.emptyPing(request, headers)

    @Suppress("DEPRECATION")
    override suspend fun legacyUnary(request: InteropRequest, headers: Metadata) = stub.legacyUnary(request, headers)
}

internal open class InteropServerBehavior {
    open suspend fun unary(request: InteropRequest): InteropResponse =
        InteropHarness.response("unary:${request.payload}")

    open suspend fun safeUnary(request: InteropRequest): InteropResponse =
        InteropHarness.response("safe:${request.payload}")

    open suspend fun idempotentUnary(request: InteropRequest): InteropResponse =
        InteropHarness.response("idem:${request.payload}")

    open fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
        repeat(request.count) { i ->
            emit(InteropHarness.response("${request.payload}-$i", i))
        }
    }

    open suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
        val payloads = requests.map { it.payload }.toList()
        return InteropHarness.response(payloads.joinToString(","), payloads.size)
    }

    open fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
        var idx = 0
        requests.collect { req ->
            emit(InteropHarness.response("bidi:${req.payload}", idx++))
        }
    }

    open suspend fun crossFileNested(request: SharedTypesProto.NestedScope.InnerPayload): LocalOuter.LocalInner =
        LocalOuter.LocalInner.newBuilder().setValue("${request.kind.name}:${request.detail}").build()

    open suspend fun emptyPing(request: Empty): SharedTypesProto.SharedEnvelope =
        SharedTypesProto.SharedEnvelope.newBuilder().setLabel("pong").build()

    open suspend fun legacyUnary(request: InteropRequest): InteropResponse =
        InteropHarness.response("legacy:${request.payload}")
}

private class KotpbInteropServer(
    private val behavior: InteropServerBehavior,
    coroutineContext: CoroutineContext,
) : KotpbInteropServiceGrpcKt.InteropServiceCoroutineImplBase(coroutineContext) {
    override suspend fun unary(request: InteropRequest) = behavior.unary(request)
    override suspend fun safeUnary(request: InteropRequest) = behavior.safeUnary(request)
    override suspend fun idempotentUnary(request: InteropRequest) = behavior.idempotentUnary(request)
    override fun serverStream(request: InteropRequest) = behavior.serverStream(request)
    override suspend fun clientStream(requests: Flow<InteropRequest>) = behavior.clientStream(requests)
    override fun bidiStream(requests: Flow<InteropRequest>) = behavior.bidiStream(requests)
    override suspend fun crossFileNested(request: SharedTypesProto.NestedScope.InnerPayload) =
        behavior.crossFileNested(request)

    override suspend fun emptyPing(request: Empty) = behavior.emptyPing(request)

    @Deprecated("Deprecated in proto")
    override suspend fun legacyUnary(request: InteropRequest) = behavior.legacyUnary(request)
}

private class KotpbLiteInteropServer(
    private val behavior: InteropServerBehavior,
    coroutineContext: CoroutineContext,
) : KotpbLiteInteropServiceGrpcKt.InteropServiceCoroutineImplBase(coroutineContext) {
    override suspend fun unary(request: InteropRequest) = behavior.unary(request)
    override suspend fun safeUnary(request: InteropRequest) = behavior.safeUnary(request)
    override suspend fun idempotentUnary(request: InteropRequest) = behavior.idempotentUnary(request)
    override fun serverStream(request: InteropRequest) = behavior.serverStream(request)
    override suspend fun clientStream(requests: Flow<InteropRequest>) = behavior.clientStream(requests)
    override fun bidiStream(requests: Flow<InteropRequest>) = behavior.bidiStream(requests)
    override suspend fun crossFileNested(request: SharedTypesProto.NestedScope.InnerPayload) =
        behavior.crossFileNested(request)

    override suspend fun emptyPing(request: Empty) = behavior.emptyPing(request)

    @Deprecated("Deprecated in proto")
    override suspend fun legacyUnary(request: InteropRequest) = behavior.legacyUnary(request)
}

private class UpstreamInteropServer(
    private val behavior: InteropServerBehavior,
    coroutineContext: CoroutineContext,
) : UpstreamInteropServiceGrpcKt.InteropServiceCoroutineImplBase(coroutineContext) {
    override suspend fun unary(request: InteropRequest) = behavior.unary(request)
    override suspend fun safeUnary(request: InteropRequest) = behavior.safeUnary(request)
    override suspend fun idempotentUnary(request: InteropRequest) = behavior.idempotentUnary(request)
    override fun serverStream(request: InteropRequest) = behavior.serverStream(request)
    override suspend fun clientStream(requests: Flow<InteropRequest>) = behavior.clientStream(requests)
    override fun bidiStream(requests: Flow<InteropRequest>) = behavior.bidiStream(requests)
    override suspend fun crossFileNested(request: SharedTypesProto.NestedScope.InnerPayload) =
        behavior.crossFileNested(request)

    override suspend fun emptyPing(request: Empty) = behavior.emptyPing(request)

    @Deprecated("Deprecated in proto")
    override suspend fun legacyUnary(request: InteropRequest) = behavior.legacyUnary(request)
}
