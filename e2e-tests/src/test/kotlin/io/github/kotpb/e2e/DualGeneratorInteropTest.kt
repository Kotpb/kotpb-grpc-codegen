package io.github.kotpb.e2e

import com.example.dual_generator_bundled.AlphaServiceGrpcKt as UpstreamAlphaServiceGrpcKt
import com.example.dual_generator_bundled.BetaServiceGrpcKt as UpstreamBetaServiceGrpcKt
import com.example.dual_generator_bundled.BundledInteropOuterClass
import com.example.dual_generator_interop.DualGeneratorInteropProto
import com.example.dual_generator_interop.InteropRequest
import com.example.dual_generator_interop.InteropResponse
import com.example.dual_generator_interop.InteropServiceGrpc
import com.example.dual_generator_interop.LocalOuter
import com.example.dual_generator_interop.kotpb.AlphaServiceGrpcKt as KotpbAlphaServiceGrpcKt
import com.example.dual_generator_interop.kotpb.BetaServiceGrpcKt as KotpbBetaServiceGrpcKt
import com.example.dual_generator_interop.kotpb.NoPackageServiceGrpcKt as KotpbNoPackageServiceGrpcKt
import com.example.dual_generator_interop.kotpb.Proto2InteropServiceGrpcKt as KotpbProto2ServiceGrpcKt
import com.example.dual_generator_no_package.NoPkgRequest
import com.example.dual_generator_no_package.NoPkgResponse
import com.example.dual_generator_no_package.NoPackageServiceGrpcKt as UpstreamNoPackageServiceGrpcKt
import com.example.dual_generator_proto2.Proto2InteropProto
import com.example.dual_generator_proto2.Proto2InteropServiceGrpcKt as UpstreamProto2ServiceGrpcKt
import com.example.dual_generator_shared.SharedTypesProto
import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.Empty
import io.github.kotpb.e2e.InteropHarness.shutdownAndAwait
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.ForwardingClientCall
import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServiceDescriptor
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.ProtoMethodDescriptorSupplier
import io.grpc.protobuf.ProtoServiceDescriptorSupplier
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.example.dual_generator_interop.InteropServiceGrpcKt as UpstreamInteropServiceGrpcKt
import com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt as KotpbInteropServiceGrpcKt
import com.example.dual_generator_interop.kotpb_lite.InteropServiceGrpcKt as KotpbLiteInteropServiceGrpcKt

class DualGeneratorInteropTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `unary, cross-file, nested, WKT, and deprecated RPCs round-trip across pairings`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        InteropHarness.withInteropRig(pairing) { client ->
            assertThat(client.unary(InteropHarness.request("hello")).payload).isEqualTo("unary:hello")
            assertThat(client.safeUnary(InteropHarness.request("safe")).payload).isEqualTo("safe:safe")
            assertThat(client.idempotentUnary(InteropHarness.request("idem")).payload).isEqualTo("idem:idem")

            val nestedReq = SharedTypesProto.NestedScope.InnerPayload.newBuilder()
                .setDetail("cross")
                .setKind(SharedTypesProto.NestedScope.Kind.KIND_SIGNAL)
                .build()
            assertThat(client.crossFileNested(nestedReq).value).isEqualTo("KIND_SIGNAL:cross")
            assertThat(client.emptyPing(Empty.getDefaultInstance()).label).isEqualTo("pong")
            assertThat(client.legacyUnary(InteropHarness.request("old")).payload).isEqualTo("legacy:old")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `server streaming RPC yields multiple responses and empty stream across pairings`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        InteropHarness.withInteropRig(pairing) { client ->
            val responses = client.serverStream(InteropHarness.request("item", count = 4)).toList()
            assertThat(responses.map { it.payload }).containsExactly("item-0", "item-1", "item-2", "item-3")
            assertThat(responses.map { it.index }).containsExactly(0, 1, 2, 3)

            val emptyResponses = client.serverStream(InteropHarness.request("empty", count = 0)).toList()
            assertThat(emptyResponses).isEmpty()
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `client streaming RPC aggregates requests across generator pairings`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        InteropHarness.withInteropRig(pairing) { client ->
            val reqs = flowOf(
                InteropHarness.request("a"),
                InteropHarness.request("b"),
                InteropHarness.request("c"),
            )
            val summary = client.clientStream(reqs)
            assertThat(summary.payload).isEqualTo("a,b,c")
            assertThat(summary.index).isEqualTo(3)

            val emptySummary = client.clientStream(emptyFlow())
            assertThat(emptySummary.payload).isEmpty()
            assertThat(emptySummary.index).isEqualTo(0)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `bidi streaming RPC round-trips multiple messages across generator pairings`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        InteropHarness.withInteropRig(pairing) { client ->
            val reqs = flowOf(
                InteropHarness.request("p"),
                InteropHarness.request("q"),
                InteropHarness.request("r"),
            )
            val responses = client.bidiStream(reqs).toList()
            assertThat(responses.map { it.payload }).containsExactly("bidi:p", "bidi:q", "bidi:r")
            assertThat(responses.map { it.index }).containsExactly(0, 1, 2)

            assertThat(client.bidiStream(emptyFlow()).toList()).isEmpty()
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("litePairings")
    fun `lite and abstract_server_methods output interoperates with upstream across all RPC shapes`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        InteropHarness.withInteropRig(pairing) { client ->
            assertThat(client.unary(InteropHarness.request("lite")).payload).isEqualTo("unary:lite")
            assertThat(client.safeUnary(InteropHarness.request("s-lite")).payload).isEqualTo("safe:s-lite")
            assertThat(client.idempotentUnary(InteropHarness.request("i-lite")).payload).isEqualTo("idem:i-lite")
            val nestedReq = SharedTypesProto.NestedScope.InnerPayload.newBuilder()
                .setDetail("lite-cross")
                .setKind(SharedTypesProto.NestedScope.Kind.KIND_SIGNAL)
                .build()
            assertThat(client.crossFileNested(nestedReq).value).isEqualTo("KIND_SIGNAL:lite-cross")
            assertThat(client.emptyPing(Empty.getDefaultInstance()).label).isEqualTo("pong")
            assertThat(client.legacyUnary(InteropHarness.request("old-lite")).payload).isEqualTo("legacy:old-lite")
            assertThat(client.serverStream(InteropHarness.request("s", count = 2)).toList().map { it.payload })
                .containsExactly("s-0", "s-1")
            assertThat(
                client.clientStream(flowOf(InteropHarness.request("x"), InteropHarness.request("y"))).payload,
            ).isEqualTo("x,y")
            assertThat(client.bidiStream(flowOf(InteropHarness.request("z"))).toList().map { it.payload })
                .containsExactly("bidi:z")
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `lite and abstract_server_methods output satisfies lite hygiene, abstract contract, and marshaller parity`() {
        val implBase = KotpbLiteInteropServiceGrpcKt.InteropServiceCoroutineImplBase::class.java
        val rpcNames = listOf(
            "unary", "safeUnary", "idempotentUnary", "serverStream",
            "clientStream", "bidiStream", "crossFileNested", "emptyPing", "legacyUnary",
        )
        for (name in rpcNames) {
            val method = implBase.declaredMethods.single { it.name == name }
            assertThat(Modifier.isAbstract(method.modifiers)).describedAs(name).isTrue()
        }

        val liteFiles = generatedKtFiles(Paths.get("build", "generated", "sources", "proto", "interopKotpbLite"))
        assertThat(liteFiles).hasSize(4)
        for (file in liteFiles) {
            val liteSource = Files.readString(file)
            assertThat(liteSource).describedAs(file.toString()).contains("ProtoLiteUtils.marshaller(")
            assertThat(liteSource).describedAs(file.toString()).doesNotContain("ProtoUtils")
            assertThat(liteSource).describedAs(file.toString()).doesNotContain("setSchemaDescriptor")
            assertThat(liteSource).describedAs(file.toString()).doesNotContain("DescriptorSupplier")
            assertThat(liteSource).describedAs(file.toString()).doesNotContain("Descriptors")
        }

        val fallbackLiteFile = Paths.get(
            "build", "generated", "sources", "proto", "interopKotpbLiteVerify",
            "grpckt", "dual_generator_lite_pkg_only", "LitePkgOnlyServiceGrpcKt.kt",
        )
        assertThat(Files.exists(fallbackLiteFile)).isTrue()

        val req = InteropHarness.request("lite-marshall", count = 9)
        val resp = InteropHarness.response("lite-resp", index = 3)
        assertMethodParity(
            KotpbLiteInteropServiceGrpcKt.getSafeUnaryMethod,
            UpstreamInteropServiceGrpcKt.safeUnaryMethod,
            req,
            resp,
            checkSchema = false,
        )
        assertMethodParity(
            KotpbLiteInteropServiceGrpcKt.getBidiStreamMethod,
            UpstreamInteropServiceGrpcKt.bidiStreamMethod,
            req,
            resp,
            checkSchema = false,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `bundled multi-service outer-class collision fixture round-trips across kotpb and upstream`() =
        runBlocking<Unit> {
            val bundledReq = BundledInteropOuterClass.BundledInterop.newBuilder().setNote("hi").build()

            InteropHarness.withChannel(
                object : UpstreamAlphaServiceGrpcKt.AlphaServiceCoroutineImplBase() {
                    override suspend fun echo(
                        request: BundledInteropOuterClass.BundledInterop,
                    ): BundledInteropOuterClass.BundledInterop =
                        request.toBuilder().setNote("upstream:${request.note}").build()
                },
                object : UpstreamBetaServiceGrpcKt.BetaServiceCoroutineImplBase() {
                    override suspend fun ping(
                        request: BundledInteropOuterClass.BundledInterop,
                    ): BundledInteropOuterClass.BundledInterop =
                        request.toBuilder().setNote("upstream-beta:${request.note}").build()
                },
            ) { channel ->
                val alphaStub = KotpbAlphaServiceGrpcKt.AlphaServiceCoroutineStub(channel)
                val betaStub = KotpbBetaServiceGrpcKt.BetaServiceCoroutineStub(channel)
                assertThat(alphaStub.echo(bundledReq).note).isEqualTo("upstream:hi")
                assertThat(betaStub.ping(bundledReq).note).isEqualTo("upstream-beta:hi")
            }

            InteropHarness.withChannel(
                object : KotpbAlphaServiceGrpcKt.AlphaServiceCoroutineImplBase() {
                    override suspend fun echo(
                        request: BundledInteropOuterClass.BundledInterop,
                    ): BundledInteropOuterClass.BundledInterop =
                        request.toBuilder().setNote("kotpb:${request.note}").build()
                },
                object : KotpbBetaServiceGrpcKt.BetaServiceCoroutineImplBase() {
                    override suspend fun ping(
                        request: BundledInteropOuterClass.BundledInterop,
                    ): BundledInteropOuterClass.BundledInterop =
                        request.toBuilder().setNote("kotpb-beta:${request.note}").build()
                },
            ) { channel ->
                val alphaStub = UpstreamAlphaServiceGrpcKt.AlphaServiceCoroutineStub(channel)
                val betaStub = UpstreamBetaServiceGrpcKt.BetaServiceCoroutineStub(channel)
                assertThat(alphaStub.echo(bundledReq).note).isEqualTo("kotpb:hi")
                assertThat(betaStub.ping(bundledReq).note).isEqualTo("kotpb-beta:hi")
            }
        }

    @Test
    fun `empty proto package fixture round-trips across kotpb and upstream with unprefixed SERVICE_NAME`() =
        runBlocking<Unit> {
            assertThat(KotpbNoPackageServiceGrpcKt.SERVICE_NAME)
                .isEqualTo(UpstreamNoPackageServiceGrpcKt.SERVICE_NAME)
                .isEqualTo("NoPackageService")

            val req = NoPkgRequest.newBuilder().setValue("root").build()
            InteropHarness.withChannel(
                object : UpstreamNoPackageServiceGrpcKt.NoPackageServiceCoroutineImplBase() {
                    override suspend fun call(request: NoPkgRequest): NoPkgResponse =
                        NoPkgResponse.newBuilder().setValue("up:${request.value}").build()
                },
            ) { channel ->
                val stub = KotpbNoPackageServiceGrpcKt.NoPackageServiceCoroutineStub(channel)
                assertThat(stub.call(req).value).isEqualTo("up:root")
            }

            InteropHarness.withChannel(
                object : KotpbNoPackageServiceGrpcKt.NoPackageServiceCoroutineImplBase() {
                    override suspend fun call(request: NoPkgRequest): NoPkgResponse =
                        NoPkgResponse.newBuilder().setValue("kotpb:${request.value}").build()
                },
            ) { channel ->
                val stub = UpstreamNoPackageServiceGrpcKt.NoPackageServiceCoroutineStub(channel)
                assertThat(stub.call(req).value).isEqualTo("kotpb:root")
            }

            InteropHarness.withChannel(
                object : KotpbNoPackageServiceGrpcKt.NoPackageServiceCoroutineImplBase() {},
            ) { channel ->
                val stub = UpstreamNoPackageServiceGrpcKt.NoPackageServiceCoroutineStub(channel)
                InteropHarness.assertRpcStatus(
                    Status.Code.UNIMPLEMENTED,
                    "Method NoPackageService.Call is unimplemented",
                ) { stub.call(req) }
            }

            InteropHarness.withChannel(
                object : UpstreamNoPackageServiceGrpcKt.NoPackageServiceCoroutineImplBase() {},
            ) { channel ->
                val stub = KotpbNoPackageServiceGrpcKt.NoPackageServiceCoroutineStub(channel)
                InteropHarness.assertRpcStatus(
                    Status.Code.UNIMPLEMENTED,
                    "Method NoPackageService.Call is unimplemented",
                ) { stub.call(req) }
            }
        }

    @Test
    fun `proto2 bundled fixture with required and optional fields round-trips across kotpb and upstream`() =
        runBlocking<Unit> {
            val defaultReq = Proto2InteropProto.Proto2Record.newBuilder().setName("p2").build()
            assertThat(defaultReq.hasWeight()).isFalse()
            assertThat(defaultReq.weight).isEqualTo(7)

            InteropHarness.withChannel(
                object : UpstreamProto2ServiceGrpcKt.Proto2InteropServiceCoroutineImplBase() {
                    override suspend fun checkRecord(
                        request: Proto2InteropProto.Proto2Record,
                    ): Proto2InteropProto.Proto2Record =
                        request.toBuilder().setName("up:${request.name}:${request.weight}").build()

                    override fun streamRecords(
                        request: Proto2InteropProto.Proto2Record,
                    ): Flow<Proto2InteropProto.Proto2Record> = flowOf(
                        request.toBuilder().setName("up-s0:${request.name}").build(),
                        request.toBuilder().setName("up-s1:${request.weight}").build(),
                    )
                },
            ) { channel ->
                val stub = KotpbProto2ServiceGrpcKt.Proto2InteropServiceCoroutineStub(channel)
                assertThat(stub.checkRecord(defaultReq).name).isEqualTo("up:p2:7")
                assertThat(stub.streamRecords(defaultReq).toList().map { it.name })
                    .containsExactly("up-s0:p2", "up-s1:7")
            }

            InteropHarness.withChannel(
                object : KotpbProto2ServiceGrpcKt.Proto2InteropServiceCoroutineImplBase() {
                    override suspend fun checkRecord(
                        request: Proto2InteropProto.Proto2Record,
                    ): Proto2InteropProto.Proto2Record =
                        request.toBuilder().setName("kotpb:${request.name}:${request.weight}").build()

                    override fun streamRecords(
                        request: Proto2InteropProto.Proto2Record,
                    ): Flow<Proto2InteropProto.Proto2Record> = flowOf(
                        request.toBuilder().setName("kotpb-s0:${request.name}").build(),
                        request.toBuilder().setName("kotpb-s1:${request.weight}").build(),
                    )
                },
            ) { channel ->
                val stub = UpstreamProto2ServiceGrpcKt.Proto2InteropServiceCoroutineStub(channel)
                assertThat(stub.checkRecord(defaultReq).name).isEqualTo("kotpb:p2:7")
                assertThat(stub.streamRecords(defaultReq).toList().map { it.name })
                    .containsExactly("kotpb-s0:p2", "kotpb-s1:7")
            }
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `ASCII, multi-valued, and binary metadata propagate across all four RPC shapes`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val observedMulti = AtomicReference<List<String>>()
        val observedBinary = AtomicReference<ByteArray?>()
        val interceptor = MetadataEchoInterceptor(observedMulti, observedBinary)

        val behavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse =
                InteropHarness.response("${request.payload}:${CTX_REQ_HEADER.get()}", 0)

            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                emit(InteropHarness.response("${request.payload}:${CTX_REQ_HEADER.get()}", 0))
            }

            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
                val items = requests.toList().joinToString(",") { it.payload }
                return InteropHarness.response("$items:${CTX_REQ_HEADER.get()}", 1)
            }

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                val ctxVal = CTX_REQ_HEADER.get()
                requests.collect { req ->
                    emit(InteropHarness.response("${req.payload}:$ctxVal", 0))
                }
            }
        }

        InteropHarness.withInteropRig(
            pairing,
            RigConfig(behavior = behavior, serverInterceptors = listOf(interceptor)),
        ) { baseClient ->
            val capturedHeaders = AtomicReference<Metadata>()
            val capturedTrailers = AtomicReference<Metadata>()
            val client = baseClient.withInterceptors(
                MetadataUtils.newCaptureMetadataInterceptor(capturedHeaders, capturedTrailers),
            )

            suspend fun assertMetadataCall(tag: String, invoke: suspend (Metadata) -> String) {
                observedMulti.set(emptyList())
                observedBinary.set(null)
                capturedHeaders.set(null)
                capturedTrailers.set(null)
                val binBytes = "bin-$tag".toByteArray()
                val reqHeaders = Metadata().apply {
                    put(REQ_HEADER_KEY, "$tag-meta")
                    put(MULTI_HEADER_KEY, "first-$tag")
                    put(MULTI_HEADER_KEY, "second-$tag")
                    put(BIN_HEADER_KEY, binBytes)
                }

                val payload = invoke(reqHeaders)
                assertThat(payload).isEqualTo("$tag:$tag-meta")
                assertThat(observedMulti.get()).containsExactly("first-$tag", "second-$tag")
                assertThat(observedBinary.get()).isEqualTo(binBytes)

                val respHeaders = capturedHeaders.get()
                val respTrailers = capturedTrailers.get()
                assertThat(respHeaders).isNotNull()
                assertThat(respTrailers).isNotNull()
                assertThat(respHeaders.get(RESP_HEADER_KEY)).isEqualTo("from-server")
                assertThat(respHeaders.get(ECHO_HEADER_KEY)).isEqualTo("$tag-meta")
                assertThat(respHeaders.get(BIN_ECHO_KEY)).isEqualTo(binBytes)
                assertThat(respTrailers.get(TRAILER_KEY)).isEqualTo("done-trailer")
            }

            assertMetadataCall("u") { h -> client.unary(InteropHarness.request("u"), h).payload }
            assertMetadataCall("ss") { h ->
                client.serverStream(InteropHarness.request("ss"), h).toList().single().payload
            }
            assertMetadataCall("cs") { h ->
                client.clientStream(flowOf(InteropHarness.request("cs")), h).payload
            }
            assertMetadataCall("bs") { h ->
                client.bidiStream(flowOf(InteropHarness.request("bs")), h).toList().single().payload
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `custom CallOptions propagate via stub build() across all four RPC shapes`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val behavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse =
                InteropHarness.response("opt:${CTX_REQ_HEADER.get()}")

            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                emit(InteropHarness.response("opt:${CTX_REQ_HEADER.get()}"))
            }

            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
                requests.toList()
                return InteropHarness.response("opt:${CTX_REQ_HEADER.get()}")
            }

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                requests.collect { emit(InteropHarness.response("opt:${CTX_REQ_HEADER.get()}")) }
            }
        }

        val serverInterceptor = MetadataEchoInterceptor(AtomicReference(), AtomicReference())
        val callOptInterceptor = object : ClientInterceptor {
            override fun <ReqT, RespT> interceptCall(
                method: MethodDescriptor<ReqT, RespT>,
                callOptions: CallOptions,
                next: Channel,
            ): ClientCall<ReqT, RespT> = object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                next.newCall(method, callOptions),
            ) {
                override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                    headers.put(REQ_HEADER_KEY, callOptions.getOption(CUSTOM_CALL_OPTION))
                    super.start(responseListener, headers)
                }
            }
        }

        InteropHarness.withInteropRig(
            pairing,
            RigConfig(behavior = behavior, serverInterceptors = listOf(serverInterceptor)),
        ) { baseClient ->
            val client = baseClient
                .withInterceptors(callOptInterceptor)
                .withOption(CUSTOM_CALL_OPTION, "custom-call-opt")

            assertThat(client.unary(InteropHarness.request("u")).payload).isEqualTo("opt:custom-call-opt")
            assertThat(client.serverStream(InteropHarness.request("s")).toList().single().payload)
                .isEqualTo("opt:custom-call-opt")
            assertThat(client.clientStream(flowOf(InteropHarness.request("c"))).payload)
                .isEqualTo("opt:custom-call-opt")
            assertThat(client.bidiStream(flowOf(InteropHarness.request("b"))).toList().single().payload)
                .isEqualTo("opt:custom-call-opt")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `deadline expiry cancels active server stream and runs server cleanup`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val finallyRan = CompletableDeferred<Unit>()
        val completionCause = CompletableDeferred<Throwable?>()

        val behavior = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                try {
                    emit(InteropHarness.response("first-before-deadline", 0))
                    awaitCancellation()
                } finally {
                    finallyRan.complete(Unit)
                }
            }.onCompletion { cause -> completionCause.complete(cause) }
        }

        InteropHarness.withInteropRig(pairing, behavior) { client ->
            warmUpChannelForDeadline(client)

            val received = mutableListOf<InteropResponse>()
            val timedClient = client.withDeadlineAfter(1_000, TimeUnit.MILLISECONDS)
            val ex = assertThrows<StatusException> {
                timedClient.serverStream(InteropHarness.request("slow")).collect { received.add(it) }
            }
            assertThat(ex.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
            assertThat(received.map { it.payload }).containsExactly("first-before-deadline")

            val cause = withTimeout(InteropHarness.TIMEOUT) {
                finallyRan.await()
                completionCause.await()
            }
            assertThat(cause).isInstanceOf(CancellationException::class.java)
        }
    }

    private suspend fun warmUpChannelForDeadline(client: InteropClient) {
        assertThat(client.unary(InteropHarness.request("warmup")).payload).isEqualTo("unary:warmup")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `server coroutineContext constructor parameter controls dispatcher and context elements`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val threadExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "custom-interop-server-thread")
        }
        val dispatcher = threadExecutor.asCoroutineDispatcher()
        val finallyRanOnThread = CompletableDeferred<String>()
        val completionCause = CompletableDeferred<Throwable?>()

        val behavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse {
                val name = currentCoroutineContext()[CoroutineName]?.name
                val threadName = Thread.currentThread().name
                return InteropHarness.response("$name|$threadName")
            }

            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                try {
                    val name = currentCoroutineContext()[CoroutineName]?.name
                    val threadName = Thread.currentThread().name
                    emit(InteropHarness.response("$name|$threadName", 0))
                    awaitCancellation()
                } finally {
                    finallyRanOnThread.complete(Thread.currentThread().name)
                }
            }.onCompletion { cause -> completionCause.complete(cause) }
        }

        try {
            InteropHarness.withInteropRig(
                pairing = pairing,
                config = RigConfig(
                    behavior = behavior,
                    serverCoroutineContext = dispatcher + CoroutineName("custom-ctx"),
                ),
            ) { client ->
                val unaryPayload = client.unary(InteropHarness.request("ctx")).payload
                assertThat(unaryPayload.substringBefore("|")).isEqualTo("custom-ctx")
                assertThat(unaryPayload.substringAfter("|")).startsWith("custom-interop-server-thread")

                val first = withTimeout(InteropHarness.TIMEOUT) {
                    client.serverStream(InteropHarness.request("ctx-stream")).first()
                }
                assertThat(first.payload.substringBefore("|")).isEqualTo("custom-ctx")
                assertThat(first.payload.substringAfter("|")).startsWith("custom-interop-server-thread")

                val cleanupThread = withTimeout(InteropHarness.TIMEOUT) {
                    finallyRanOnThread.await()
                }
                val cause = withTimeout(InteropHarness.TIMEOUT) { completionCause.await() }
                assertThat(cleanupThread).startsWith("custom-interop-server-thread")
                assertThat(cause).isInstanceOf(CancellationException::class.java)
            }
        } finally {
            dispatcher.close()
            threadExecutor.shutdownAndAwait()
        }
    }

    @Test
    fun `ServiceDescriptor, SERVICE_NAME, custom options, and Deprecated annotations match upstream`() {
        assertThat(KotpbInteropServiceGrpcKt.SERVICE_NAME)
            .isEqualTo(UpstreamInteropServiceGrpcKt.SERVICE_NAME)
            .isEqualTo("dual_generator_interop.InteropService")

        val kotpbService = KotpbInteropServiceGrpcKt.serviceDescriptor
        val upstreamService = UpstreamInteropServiceGrpcKt.serviceDescriptor

        assertThat(kotpbService.name).isEqualTo(upstreamService.name)
        assertThat(kotpbService.methods.map { it.fullMethodName })
            .containsExactlyElementsOf(upstreamService.methods.map { it.fullMethodName })
            .hasSize(9)

        assertThat(KotpbInteropServiceGrpcKt.InteropServiceCoroutineStub.serviceDescriptor)
            .isSameAs(kotpbService)
        assertThat(KotpbInteropServiceGrpcKt.InteropServiceCoroutineImplBase.serviceDescriptor)
            .isSameAs(kotpbService)

        val kotpbSupplier = kotpbService.schemaDescriptor as ProtoServiceDescriptorSupplier
        val upstreamSupplier = upstreamService.schemaDescriptor as ProtoServiceDescriptorSupplier
        assertThat(kotpbSupplier.fileDescriptor).isSameAs(DualGeneratorInteropProto.getDescriptor())
        assertThat(kotpbSupplier.fileDescriptor).isSameAs(upstreamSupplier.fileDescriptor)
        assertThat(kotpbSupplier.serviceDescriptor).isSameAs(upstreamSupplier.serviceDescriptor)
        assertThat(kotpbSupplier.serviceDescriptor.options.getExtension(DualGeneratorInteropProto.interopServiceTag))
            .isEqualTo(
                upstreamSupplier.serviceDescriptor.options.getExtension(
                    DualGeneratorInteropProto.interopServiceTag,
                ),
            )
            .isEqualTo("interop-svc")

        assertAdditionalFixturesDescriptors()
        assertDeprecatedAnnotations()
        assertGeneratedKotpbHasNoGrpcJavaReferences()
    }

    private fun assertAdditionalFixturesDescriptors() {
        assertServiceDescriptorParity(
            KotpbAlphaServiceGrpcKt.SERVICE_NAME,
            UpstreamAlphaServiceGrpcKt.SERVICE_NAME,
            KotpbAlphaServiceGrpcKt.serviceDescriptor,
            UpstreamAlphaServiceGrpcKt.serviceDescriptor,
            BundledInteropOuterClass.getDescriptor(),
        )
        assertServiceDescriptorParity(
            KotpbBetaServiceGrpcKt.SERVICE_NAME,
            UpstreamBetaServiceGrpcKt.SERVICE_NAME,
            KotpbBetaServiceGrpcKt.serviceDescriptor,
            UpstreamBetaServiceGrpcKt.serviceDescriptor,
            BundledInteropOuterClass.getDescriptor(),
        )
        assertServiceDescriptorParity(
            KotpbNoPackageServiceGrpcKt.SERVICE_NAME,
            UpstreamNoPackageServiceGrpcKt.SERVICE_NAME,
            KotpbNoPackageServiceGrpcKt.serviceDescriptor,
            UpstreamNoPackageServiceGrpcKt.serviceDescriptor,
            com.example.dual_generator_no_package.NoPackageInterop.getDescriptor(),
        )
        assertServiceDescriptorParity(
            KotpbProto2ServiceGrpcKt.SERVICE_NAME,
            UpstreamProto2ServiceGrpcKt.SERVICE_NAME,
            KotpbProto2ServiceGrpcKt.serviceDescriptor,
            UpstreamProto2ServiceGrpcKt.serviceDescriptor,
            Proto2InteropProto.getDescriptor(),
        )
        val p2Sample = Proto2InteropProto.Proto2Record.newBuilder().setName("p2").build()
        assertMethodParity(
            KotpbProto2ServiceGrpcKt.getCheckRecordMethod,
            UpstreamProto2ServiceGrpcKt.checkRecordMethod,
            p2Sample,
            p2Sample,
        )
        assertMethodParity(
            KotpbProto2ServiceGrpcKt.getStreamRecordsMethod,
            UpstreamProto2ServiceGrpcKt.streamRecordsMethod,
            p2Sample,
            p2Sample,
        )
    }

    private fun assertServiceDescriptorParity(
        kotpbName: String,
        upstreamName: String,
        kotpbService: ServiceDescriptor,
        upstreamService: ServiceDescriptor,
        expectedFileDescriptor: FileDescriptor,
    ) {
        assertThat(kotpbName).isEqualTo(upstreamName)
        assertThat(kotpbService.name).isEqualTo(upstreamService.name)
        assertThat(kotpbService.methods.map { it.fullMethodName })
            .containsExactlyElementsOf(upstreamService.methods.map { it.fullMethodName })

        val kotpbSupplier = kotpbService.schemaDescriptor as ProtoServiceDescriptorSupplier
        val upstreamSupplier = upstreamService.schemaDescriptor as ProtoServiceDescriptorSupplier
        assertThat(kotpbSupplier.fileDescriptor).isSameAs(expectedFileDescriptor)
        assertThat(kotpbSupplier.fileDescriptor).isSameAs(upstreamSupplier.fileDescriptor)
        assertThat(kotpbSupplier.serviceDescriptor).isSameAs(upstreamSupplier.serviceDescriptor)
    }

    @Suppress("DEPRECATION")
    private fun assertDeprecatedAnnotations() {
        val legacyTargets = listOf(
            KotpbInteropServiceGrpcKt.InteropServiceCoroutineStub::class.java,
            UpstreamInteropServiceGrpcKt.InteropServiceCoroutineStub::class.java,
            KotpbInteropServiceGrpcKt.InteropServiceCoroutineImplBase::class.java,
            UpstreamInteropServiceGrpcKt.InteropServiceCoroutineImplBase::class.java,
        )
        for (target in legacyTargets) {
            val method = target.declaredMethods.single { it.name == "legacyUnary" }
            assertThat(method.getAnnotation(Deprecated::class.java)).describedAs(target.name).isNotNull()
        }

        // Kotpb propagates service deprecation to Stub/ImplBase; upstream 1.5.0 omits it.
        val kotpbBetaTargets = listOf(
            KotpbBetaServiceGrpcKt.BetaServiceCoroutineStub::class.java,
            KotpbBetaServiceGrpcKt.BetaServiceCoroutineImplBase::class.java,
        )
        for (target in kotpbBetaTargets) {
            assertThat(target.getAnnotation(Deprecated::class.java)).describedAs(target.name).isNotNull()
        }
        val upstreamBetaTargets = listOf(
            UpstreamBetaServiceGrpcKt.BetaServiceCoroutineStub::class.java,
            UpstreamBetaServiceGrpcKt.BetaServiceCoroutineImplBase::class.java,
        )
        for (target in upstreamBetaTargets) {
            assertThat(target.getAnnotation(Deprecated::class.java)).describedAs(target.name).isNull()
        }
    }

    private fun assertGeneratedKotpbHasNoGrpcJavaReferences() {
        val roots = listOf(
            Paths.get("build", "generated", "sources", "proto", "interopKotpb"),
            Paths.get("build", "generated", "sources", "proto", "interopKotpbLite"),
        )
        val forbidden = Regex("""\b\w+Grpc\b""")
        for (root in roots) {
            val files = generatedKtFiles(root)
            assertThat(files).hasSize(4)
            for (file in files) {
                val source = Files.readString(file)
                assertThat(forbidden.find(source)?.value).describedAs(file.toString()).isNull()
            }
        }
    }

    private fun generatedKtFiles(root: Path): List<Path> =
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                .sorted()
                .toList()
        }

    @Test
    @Suppress("DEPRECATION")
    fun `MethodDescriptors match upstream across name, type, idempotency, tracing, marshallers, options, and schema`() {
        val sampleReq = InteropHarness.request("marshall-req", count = 42)
        val sampleResp = InteropHarness.response("marshall-resp", index = 7)

        val pairs = listOf(
            KotpbInteropServiceGrpcKt.getUnaryMethod to UpstreamInteropServiceGrpcKt.unaryMethod,
            KotpbInteropServiceGrpcKt.getSafeUnaryMethod to UpstreamInteropServiceGrpcKt.safeUnaryMethod,
            KotpbInteropServiceGrpcKt.getIdempotentUnaryMethod to UpstreamInteropServiceGrpcKt.idempotentUnaryMethod,
            KotpbInteropServiceGrpcKt.getServerStreamMethod to UpstreamInteropServiceGrpcKt.serverStreamMethod,
            KotpbInteropServiceGrpcKt.getClientStreamMethod to UpstreamInteropServiceGrpcKt.clientStreamMethod,
            KotpbInteropServiceGrpcKt.getBidiStreamMethod to UpstreamInteropServiceGrpcKt.bidiStreamMethod,
            KotpbInteropServiceGrpcKt.getLegacyUnaryMethod to UpstreamInteropServiceGrpcKt.legacyUnaryMethod,
        )
        for ((kotpbDesc, upstreamDesc) in pairs) {
            assertMethodParity(kotpbDesc, upstreamDesc, sampleReq, sampleResp)
        }

        assertMethodParity(
            KotpbInteropServiceGrpcKt.getCrossFileNestedMethod,
            UpstreamInteropServiceGrpcKt.crossFileNestedMethod,
            SharedTypesProto.NestedScope.InnerPayload.newBuilder()
                .setDetail("d")
                .setKind(SharedTypesProto.NestedScope.Kind.KIND_SIGNAL)
                .build(),
            LocalOuter.LocalInner.newBuilder().setValue("v").build(),
        )
        assertMethodParity(
            KotpbInteropServiceGrpcKt.getEmptyPingMethod,
            UpstreamInteropServiceGrpcKt.emptyPingMethod,
            Empty.getDefaultInstance(),
            SharedTypesProto.SharedEnvelope.newBuilder().setLabel("lbl").build(),
        )

        val kotpbUnarySupplier =
            KotpbInteropServiceGrpcKt.getUnaryMethod.schemaDescriptor as ProtoMethodDescriptorSupplier
        val upstreamUnarySupplier =
            UpstreamInteropServiceGrpcKt.unaryMethod.schemaDescriptor as ProtoMethodDescriptorSupplier
        assertThat(kotpbUnarySupplier.methodDescriptor.options.getExtension(DualGeneratorInteropProto.interopMethodTag))
            .isEqualTo(
                upstreamUnarySupplier.methodDescriptor.options.getExtension(
                    DualGeneratorInteropProto.interopMethodTag,
                ),
            )
            .isEqualTo("unary-tag")

        assertThat(KotpbInteropServiceGrpcKt.getUnaryMethod.fullMethodName)
            .isEqualTo(InteropServiceGrpc.getUnaryMethod().fullMethodName)
        assertThat(KotpbInteropServiceGrpcKt.getSafeUnaryMethod.isSafe).isTrue()
        assertThat(KotpbInteropServiceGrpcKt.getSafeUnaryMethod.isIdempotent).isTrue()
        assertThat(KotpbInteropServiceGrpcKt.getIdempotentUnaryMethod.isSafe).isFalse()
        assertThat(KotpbInteropServiceGrpcKt.getIdempotentUnaryMethod.isIdempotent).isTrue()
        assertThat(KotpbInteropServiceGrpcKt.getUnaryMethod.isSafe).isFalse()
        assertThat(KotpbInteropServiceGrpcKt.getUnaryMethod.isIdempotent).isFalse()
        assertThat(KotpbInteropServiceGrpcKt.getUnaryMethod.type).isEqualTo(MethodDescriptor.MethodType.UNARY)
        assertThat(KotpbInteropServiceGrpcKt.getServerStreamMethod.type)
            .isEqualTo(MethodDescriptor.MethodType.SERVER_STREAMING)
        assertThat(KotpbInteropServiceGrpcKt.getClientStreamMethod.type)
            .isEqualTo(MethodDescriptor.MethodType.CLIENT_STREAMING)
        assertThat(KotpbInteropServiceGrpcKt.getBidiStreamMethod.type)
            .isEqualTo(MethodDescriptor.MethodType.BIDI_STREAMING)
    }

    private fun <Req, Resp> assertMethodParity(
        kotpbDesc: MethodDescriptor<Req, Resp>,
        upstreamDesc: MethodDescriptor<Req, Resp>,
        sampleReq: Req,
        sampleResp: Resp,
        checkSchema: Boolean = true,
    ) {
        assertThat(kotpbDesc.fullMethodName).isEqualTo(upstreamDesc.fullMethodName)
        assertThat(kotpbDesc.serviceName).isEqualTo(upstreamDesc.serviceName)
        assertThat(kotpbDesc.bareMethodName).isEqualTo(upstreamDesc.bareMethodName)
        assertThat(kotpbDesc.type).isEqualTo(upstreamDesc.type)
        assertThat(kotpbDesc.isSafe).isEqualTo(upstreamDesc.isSafe)
        assertThat(kotpbDesc.isIdempotent).isEqualTo(upstreamDesc.isIdempotent)
        assertThat(kotpbDesc.isSampledToLocalTracing).isEqualTo(upstreamDesc.isSampledToLocalTracing)

        if (checkSchema) {
            val kotpbSupplier = kotpbDesc.schemaDescriptor as ProtoMethodDescriptorSupplier
            val upstreamSupplier = upstreamDesc.schemaDescriptor as ProtoMethodDescriptorSupplier
            assertThat(kotpbSupplier.methodDescriptor).isSameAs(upstreamSupplier.methodDescriptor)
            assertThat(kotpbSupplier.serviceDescriptor).isSameAs(upstreamSupplier.serviceDescriptor)
        } else {
            assertThat(kotpbDesc.schemaDescriptor).isNull()
        }

        val reqBytes = ByteString.readFrom(upstreamDesc.streamRequest(sampleReq))
        assertThat(kotpbDesc.parseRequest(reqBytes.newInput())).isEqualTo(sampleReq)
        val respBytes = ByteString.readFrom(kotpbDesc.streamResponse(sampleResp))
        assertThat(upstreamDesc.parseResponse(respBytes.newInput())).isEqualTo(sampleResp)
    }

    private class MetadataEchoInterceptor(
        private val observedMulti: AtomicReference<List<String>>,
        private val observedBinary: AtomicReference<ByteArray?>,
    ) : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> {
            val reqHeader = headers.get(REQ_HEADER_KEY)
            val binHeader = headers.get(BIN_HEADER_KEY)
            observedMulti.set(headers.getAll(MULTI_HEADER_KEY)?.toList().orEmpty())
            observedBinary.set(binHeader)
            val ctx = Context.current().withValue(CTX_REQ_HEADER, reqHeader)
            val forwardingCall = object : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                override fun sendHeaders(responseHeaders: Metadata) {
                    responseHeaders.put(RESP_HEADER_KEY, "from-server")
                    if (reqHeader != null) responseHeaders.put(ECHO_HEADER_KEY, reqHeader)
                    if (binHeader != null) responseHeaders.put(BIN_ECHO_KEY, binHeader)
                    super.sendHeaders(responseHeaders)
                }

                override fun close(status: Status, trailers: Metadata) {
                    trailers.put(TRAILER_KEY, "done-trailer")
                    super.close(status, trailers)
                }
            }
            return Contexts.interceptCall(ctx, forwardingCall, headers, next)
        }
    }

    companion object {
        private val REQ_HEADER_KEY = Metadata.Key.of("x-interop-request", Metadata.ASCII_STRING_MARSHALLER)
        private val MULTI_HEADER_KEY = Metadata.Key.of("x-interop-multi", Metadata.ASCII_STRING_MARSHALLER)
        private val BIN_HEADER_KEY = Metadata.Key.of("x-interop-bin-bin", Metadata.BINARY_BYTE_MARSHALLER)
        private val RESP_HEADER_KEY = Metadata.Key.of("x-interop-response", Metadata.ASCII_STRING_MARSHALLER)
        private val ECHO_HEADER_KEY = Metadata.Key.of("x-interop-request-echo", Metadata.ASCII_STRING_MARSHALLER)
        private val BIN_ECHO_KEY = Metadata.Key.of("x-interop-bin-echo-bin", Metadata.BINARY_BYTE_MARSHALLER)
        private val TRAILER_KEY = Metadata.Key.of("x-interop-trailer", Metadata.ASCII_STRING_MARSHALLER)
        private val CTX_REQ_HEADER = Context.key<String>("interop-request-header")
        private val CUSTOM_CALL_OPTION = CallOptions.Key.createWithDefault("interop-call-opt", "unset")

        @JvmStatic
        fun standardPairings(): List<GeneratorPairing> = InteropHarness.standardPairings()

        @JvmStatic
        fun litePairings(): List<GeneratorPairing> = InteropHarness.litePairings()
    }
}
