package io.github.kotpb.e2e

import com.example.dual_generator_interop.InteropRequest
import com.example.dual_generator_interop.InteropResponse
import io.github.kotpb.e2e.InteropHarness.shutdownAndAwait
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.net.URLClassLoader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt as KotpbInteropServiceGrpcKt

class DualGeneratorCancellationAndErrorTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `serverStream cancellation via first(), take(2), and Job cancel() stops emission and runs cleanup`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        verifyServerStreamCancellation(pairing, takeCount = 1, useExternalCancel = false)
        verifyServerStreamCancellation(pairing, takeCount = 2, useExternalCancel = false)
        verifyServerStreamCancellation(pairing, takeCount = 2, useExternalCancel = true)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `bidiStream cancellation via first(), take(2), and Job cancel() cleans up server and request flows`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        verifyBidiStreamCancellation(pairing, takeCount = 1, useExternalCancel = false)
        verifyBidiStreamCancellation(pairing, takeCount = 2, useExternalCancel = false)
        verifyBidiStreamCancellation(pairing, takeCount = 2, useExternalCancel = true)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `client cancelling in-flight unary and clientStream RPCs cancels server and runs cleanup`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val unaryStarted = CompletableDeferred<Unit>()
        val unaryCleanedUp = CompletableDeferred<Unit>()
        val unarySawCancel = CompletableDeferred<Unit>()

        val csStarted = CompletableDeferred<Unit>()
        val csServerCleanedUp = CompletableDeferred<Unit>()
        val csServerSawCancel = CompletableDeferred<Unit>()
        val csClientCleanedUp = CompletableDeferred<Unit>()

        val behavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse {
                try {
                    unaryStarted.complete(Unit)
                    awaitCancellation()
                } catch (e: CancellationException) {
                    unarySawCancel.complete(Unit)
                    throw e
                } finally {
                    unaryCleanedUp.complete(Unit)
                }
            }

            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
                try {
                    requests.first()
                    csStarted.complete(Unit)
                    awaitCancellation()
                } catch (e: CancellationException) {
                    csServerSawCancel.complete(Unit)
                    throw e
                } finally {
                    csServerCleanedUp.complete(Unit)
                }
            }
        }

        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val unaryJob = launch { client.unary(InteropHarness.request("cancel-unary")) }
            withTimeout(InteropHarness.TIMEOUT) { unaryStarted.await() }
            unaryJob.cancelAndJoin()
            withTimeout(InteropHarness.TIMEOUT) {
                unarySawCancel.await()
                unaryCleanedUp.await()
            }

            val csRequests = openRequestFlow("first", csClientCleanedUp)
            val csJob = launch { client.clientStream(csRequests) }
            withTimeout(InteropHarness.TIMEOUT) { csStarted.await() }
            csJob.cancelAndJoin()
            withTimeout(InteropHarness.TIMEOUT) {
                csClientCleanedUp.await()
                csServerSawCancel.await()
                csServerCleanedUp.await()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `clientStream early normal return cancels open client request flow`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val clientCleanedUp = CompletableDeferred<Unit>()
        val behavior = object : InteropServerBehavior() {
            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
                val first = requests.first()
                return InteropHarness.response("early:${first.payload}", 1)
            }
        }
        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val reqs = openRequestFlow("first", clientCleanedUp)
            val resp = withTimeout(InteropHarness.TIMEOUT) { client.clientStream(reqs) }
            assertThat(resp.payload).isEqualTo("early:first")
            withTimeout(InteropHarness.TIMEOUT) { clientCleanedUp.await() }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `clientStream immediate StatusException fails promptly and cleans up started request flow`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val immediateReject = object : InteropServerBehavior() {
            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse =
                throw StatusException(Status.INVALID_ARGUMENT.withDescription("reject immediately"))
        }
        InteropHarness.withInteropRig(pairing, immediateReject) { client ->
            val entered = AtomicBoolean(false)
            val cleanedUp = AtomicBoolean(false)
            val hungReqs = flow<InteropRequest> {
                try {
                    entered.set(true)
                    awaitCancellation()
                } finally {
                    cleanedUp.set(true)
                }
            }
            withTimeout(InteropHarness.TIMEOUT) {
                InteropHarness.assertRpcStatus(Status.Code.INVALID_ARGUMENT, "reject immediately") {
                    client.clientStream(hungReqs)
                }
            }
            assertThat(cleanedUp.get()).isEqualTo(entered.get())
        }

        val requestFlowEntered = CompletableDeferred<Unit>()
        val startedFlowCleanedUp = CompletableDeferred<Unit>()
        val rejectBeforeItem = object : InteropServerBehavior() {
            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse = coroutineScope {
                launch { requests.collect {} }
                requestFlowEntered.await()
                throw StatusException(Status.INVALID_ARGUMENT.withDescription("reject before item"))
            }
        }
        InteropHarness.withInteropRig(pairing, rejectBeforeItem) { client ->
            val hungAfterEnter = flow<InteropRequest> {
                try {
                    requestFlowEntered.complete(Unit)
                    awaitCancellation()
                } finally {
                    startedFlowCleanedUp.complete(Unit)
                }
            }
            withTimeout(InteropHarness.TIMEOUT) {
                InteropHarness.assertRpcStatus(Status.Code.INVALID_ARGUMENT, "reject before item") {
                    client.clientStream(hungAfterEnter)
                }
                startedFlowCleanedUp.await()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `clientStream StatusException after first request cancels open client request flow`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val clientCleanedUp = CompletableDeferred<Unit>()
        val behavior = object : InteropServerBehavior() {
            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
                requests.first()
                throw StatusException(Status.INVALID_ARGUMENT.withDescription("reject after first"))
            }
        }
        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val reqs = openRequestFlow("first", clientCleanedUp)
            InteropHarness.assertRpcStatus(Status.Code.INVALID_ARGUMENT, "reject after first") {
                client.clientStream(reqs)
            }
            withTimeout(InteropHarness.TIMEOUT) { clientCleanedUp.await() }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `bidiStream StatusException after first request cancels open client request flow`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val clientCleanedUp = CompletableDeferred<Unit>()
        val behavior = object : InteropServerBehavior() {
            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                val first = requests.first()
                emit(InteropHarness.response("ack:${first.payload}", 0))
                throw StatusException(Status.PERMISSION_DENIED.withDescription("bidi rejected"))
            }
        }
        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val reqs = openRequestFlow("req0", clientCleanedUp)
            val collected = mutableListOf<InteropResponse>()
            InteropHarness.assertRpcStatus(Status.Code.PERMISSION_DENIED, "bidi rejected") {
                client.bidiStream(reqs).collect { collected.add(it) }
            }
            assertThat(collected.map { it.payload }).containsExactly("ack:req0")
            withTimeout(InteropHarness.TIMEOUT) { clientCleanedUp.await() }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `client request flow exception in clientStream and bidiStream cancels server and runs cleanup`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val csServerCleanedUp = CompletableDeferred<Unit>()
        val csServerCause = CompletableDeferred<Throwable?>()
        val csReachedAfterToList = CompletableDeferred<Unit>()
        val bidiServerCleanedUp = CompletableDeferred<Unit>()
        val bidiServerCause = CompletableDeferred<Throwable?>()

        val behavior = requestFailureServerBehavior(
            csServerCleanedUp,
            csServerCause,
            csReachedAfterToList,
            bidiServerCleanedUp,
            bidiServerCause,
        )

        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val failingClientStreamReqs = flow {
                emit(InteropHarness.request("one"))
                error("client-stream-boom")
            }
            val csEx = assertThrows<IllegalStateException> {
                client.clientStream(failingClientStreamReqs)
            }
            assertThat(csEx).hasMessage("client-stream-boom")
            withTimeout(InteropHarness.TIMEOUT) {
                csServerCleanedUp.await()
                assertThat(csServerCause.await()).isInstanceOf(CancellationException::class.java)
            }
            assertThat(csReachedAfterToList.isCompleted).isFalse()

            val failingBidiReqs = flow {
                emit(InteropHarness.request("one"))
                error("bidi-client-boom")
            }
            val bidiEx = assertThrows<IllegalStateException> {
                client.bidiStream(failingBidiReqs).toList()
            }
            assertThat(bidiEx).hasMessage("bidi-client-boom")
            withTimeout(InteropHarness.TIMEOUT) {
                bidiServerCleanedUp.await()
                assertThat(bidiServerCause.await()).isInstanceOf(CancellationException::class.java)
            }
        }
    }

    private fun requestFailureServerBehavior(
        csCleanedUp: CompletableDeferred<Unit>,
        csCause: CompletableDeferred<Throwable?>,
        csReachedAfterToList: CompletableDeferred<Unit>,
        bidiCleanedUp: CompletableDeferred<Unit>,
        bidiCause: CompletableDeferred<Throwable?>,
    ): InteropServerBehavior = object : InteropServerBehavior() {
        override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse {
            try {
                requests.toList()
                csReachedAfterToList.complete(Unit)
                error("unreachable")
            } catch (e: CancellationException) {
                csCause.complete(e)
                throw e
            } finally {
                csCleanedUp.complete(Unit)
            }
        }

        override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
            try {
                requests.collect { emit(InteropHarness.response("echo:${it.payload}")) }
            } finally {
                bidiCleanedUp.complete(Unit)
            }
        }.onCompletion { cause -> bidiCause.complete(cause) }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `StatusException codes, descriptions, and trailers propagate across all four RPC shapes`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val behavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse =
                throw StatusException(
                    Status.INVALID_ARGUMENT.withDescription("bad unary"),
                    InteropHarness.trailerMetadata("unary-err"),
                )

            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                throw StatusException(
                    Status.FAILED_PRECONDITION.withDescription("bad server stream"),
                    InteropHarness.trailerMetadata("server-stream-err"),
                )
            }

            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse =
                throw StatusException(
                    Status.PERMISSION_DENIED.withDescription("bad client stream"),
                    InteropHarness.trailerMetadata("client-stream-err"),
                )

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                throw StatusException(
                    Status.RESOURCE_EXHAUSTED.withDescription("bad bidi stream"),
                    InteropHarness.trailerMetadata("bidi-stream-err"),
                )
            }
        }

        InteropHarness.withInteropRig(pairing, behavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.INVALID_ARGUMENT, "bad unary", "unary-err") {
                client.unary(InteropHarness.request("u"))
            }
            InteropHarness.assertRpcStatus(Status.Code.FAILED_PRECONDITION, "bad server stream", "server-stream-err") {
                client.serverStream(InteropHarness.request("ss")).toList()
            }
            InteropHarness.assertRpcStatus(Status.Code.PERMISSION_DENIED, "bad client stream", "client-stream-err") {
                client.clientStream(flowOf(InteropHarness.request("cs")))
            }
            InteropHarness.assertRpcStatus(Status.Code.RESOURCE_EXHAUSTED, "bad bidi stream", "bidi-stream-err") {
                client.bidiStream(flowOf(InteropHarness.request("bs"))).toList()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `synchronous streaming throws before returning Flow propagate identically`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val syncStatusBehavior = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> =
                throw StatusException(Status.NOT_FOUND.withDescription("sync ss"))

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> =
                throw StatusException(Status.DATA_LOSS.withDescription("sync bidi"))
        }
        InteropHarness.withInteropRig(pairing, syncStatusBehavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.NOT_FOUND, "sync ss") {
                client.serverStream(InteropHarness.request("s")).toList()
            }
            InteropHarness.assertRpcStatus(Status.Code.DATA_LOSS, "sync bidi") {
                client.bidiStream(flowOf(InteropHarness.request("b"))).toList()
            }
        }

        val syncUnknownBehavior = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = error("sync ss boom")
            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = error("sync bidi boom")
        }
        InteropHarness.withInteropRig(pairing, syncUnknownBehavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.serverStream(InteropHarness.request("s")).toList()
            }
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.bidiStream(flowOf(InteropHarness.request("b"))).toList()
            }
        }

        val syncCancelBehavior = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> =
                throw CancellationException("sync ss cancel")

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> =
                throw CancellationException("sync bidi cancel")
        }
        InteropHarness.withInteropRig(pairing, syncCancelBehavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.CANCELLED) {
                client.serverStream(InteropHarness.request("s")).toList()
            }
            InteropHarness.assertRpcStatus(Status.Code.CANCELLED) {
                client.bidiStream(flowOf(InteropHarness.request("b"))).toList()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `mid-stream server errors after partial emission propagate and clean up`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val ssFinally = CompletableDeferred<Unit>()
        val bidiFinally = CompletableDeferred<Unit>()
        val midStreamBehavior = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                try {
                    emit(InteropHarness.response("ss-0", 0))
                    emit(InteropHarness.response("ss-1", 1))
                    throw StatusException(
                        Status.UNAVAILABLE.withDescription("mid ss fail"),
                        InteropHarness.trailerMetadata("mid-ss"),
                    )
                } finally {
                    ssFinally.complete(Unit)
                }
            }

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                try {
                    emit(InteropHarness.response("bidi-0", 0))
                    emit(InteropHarness.response("bidi-1", 1))
                    error("mid bidi boom")
                } finally {
                    bidiFinally.complete(Unit)
                }
            }
        }
        InteropHarness.withInteropRig(pairing, midStreamBehavior) { client ->
            val ssReceived = mutableListOf<InteropResponse>()
            InteropHarness.assertRpcStatus(Status.Code.UNAVAILABLE, "mid ss fail", "mid-ss") {
                client.serverStream(InteropHarness.request("ss")).collect { ssReceived.add(it) }
            }
            assertThat(ssReceived.map { it.payload }).containsExactly("ss-0", "ss-1")
            withTimeout(InteropHarness.TIMEOUT) { ssFinally.await() }

            val bidiReceived = mutableListOf<InteropResponse>()
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.bidiStream(flowOf(InteropHarness.request("b"))).collect { bidiReceived.add(it) }
            }
            assertThat(bidiReceived.map { it.payload }).containsExactly("bidi-0", "bidi-1")
            withTimeout(InteropHarness.TIMEOUT) { bidiFinally.await() }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `explicit server CancellationException maps to CANCELLED across all RPC shapes`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val serverCancelBehavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse =
                throw CancellationException("server cancelled unary")

            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                throw CancellationException("server cancelled ss")
            }

            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse =
                throw CancellationException("server cancelled cs")

            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                throw CancellationException("server cancelled bidi")
            }
        }
        InteropHarness.withInteropRig(pairing, serverCancelBehavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.CANCELLED) { client.unary(InteropHarness.request("u")) }
            InteropHarness.assertRpcStatus(Status.Code.CANCELLED) {
                client.serverStream(InteropHarness.request("s")).toList()
            }
            InteropHarness.assertRpcStatus(Status.Code.CANCELLED) {
                client.clientStream(flowOf(InteropHarness.request("c")))
            }
            InteropHarness.assertRpcStatus(Status.Code.CANCELLED) {
                client.bidiStream(flowOf(InteropHarness.request("b"))).toList()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `unimplemented defaults and non-status exceptions map identically across pairings`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        InteropHarness.withInteropRig(pairing, behavior = null) { client ->
            InteropHarness.assertAllShapesUnimplemented(client)
        }

        val throwingBehavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse = error("unary boom")
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow { error("stream boom") }
            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse = error("client boom")
            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow { error("bidi boom") }
        }
        InteropHarness.withInteropRig(pairing, throwingBehavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) { client.unary(InteropHarness.request("u")) }
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.serverStream(InteropHarness.request("s")).toList()
            }
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.clientStream(flowOf(InteropHarness.request("c")))
            }
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.bidiStream(flowOf(InteropHarness.request("b"))).toList()
            }
        }
    }

    @Test
    fun `upstream client calling kotpb server methods with synchronous or in-flow TODO() receives UNIMPLEMENTED`() =
        runBlocking<Unit> {
            verifyTodoReturnsUnimplemented(GeneratorPairing(Generator.UPSTREAM, Generator.KOTPB))
            verifyTodoReturnsUnimplemented(GeneratorPairing(Generator.UPSTREAM, Generator.KOTPB_LITE))
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("litePairings")
    fun `lite pairings propagate cancellation and errors across generators`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        verifyServerStreamCancellation(pairing, takeCount = 1, useExternalCancel = false)

        val errBehavior = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse =
                throw StatusException(
                    Status.INVALID_ARGUMENT.withDescription("lite-err"),
                    InteropHarness.trailerMetadata("lite-trailer"),
                )

            override fun serverStream(request: InteropRequest): Flow<InteropResponse> =
                flow { error("lite-boom") }
        }
        InteropHarness.withInteropRig(pairing, errBehavior) { client ->
            InteropHarness.assertRpcStatus(Status.Code.INVALID_ARGUMENT, "lite-err", "lite-trailer") {
                client.unary(InteropHarness.request("u"))
            }
            InteropHarness.assertRpcStatus(Status.Code.UNKNOWN) {
                client.serverStream(InteropHarness.request("s")).toList()
            }
        }
    }

    private suspend fun verifyTodoReturnsUnimplemented(pairing: GeneratorPairing) {
        val syncTodo = object : InteropServerBehavior() {
            override suspend fun unary(request: InteropRequest): InteropResponse = TODO("unary")
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = TODO("sync ss")
            override suspend fun clientStream(requests: Flow<InteropRequest>): InteropResponse = TODO("cs")
            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = TODO("sync bidi")
        }
        InteropHarness.withInteropRig(pairing, syncTodo) { client ->
            InteropHarness.assertAllShapesUnimplemented(client)
        }

        val inFlowTodo = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow { TODO("in-flow ss") }
            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> =
                flow { TODO("in-flow bidi") }
        }
        InteropHarness.withInteropRig(pairing, inFlowTodo) { client ->
            InteropHarness.assertUnimplemented("ServerStream") {
                client.serverStream(InteropHarness.request("s")).toList()
            }
            InteropHarness.assertUnimplemented("BidiStream") {
                client.bidiStream(flowOf(InteropHarness.request("b"))).toList()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("standardPairings")
    fun `concurrent RPCs and stream cancellations succeed across separate client and server executors`(
        pairing: GeneratorPairing,
    ) = runBlocking<Unit> {
        val clientExecutor = Executors.newFixedThreadPool(4)
        val serverExecutor = Executors.newFixedThreadPool(4)
        val clientDispatcher = clientExecutor.asCoroutineDispatcher()
        val cancelledCleanups = AtomicInteger(0)
        val allCancelsCleaned = CompletableDeferred<Unit>()
        val expectedCancels = 8

        val behavior = concurrentStreamBehavior(expectedCancels, cancelledCleanups, allCancelsCleaned)

        try {
            InteropHarness.withInteropRig(
                pairing,
                RigConfig(behavior = behavior, executor = serverExecutor),
            ) { client ->
                coroutineScope {
                    val unaryJobs = (0 until 8).map { i ->
                        async(clientDispatcher) { client.unary(InteropHarness.request("u-$i")).payload }
                    }
                    val streamJobs = (0 until 8).map { i ->
                        async(clientDispatcher) {
                            client.serverStream(InteropHarness.request("s-$i", count = 3))
                                .toList()
                                .map { it.payload }
                        }
                    }
                    val cancelJobs = (0 until expectedCancels).map { i ->
                        async(clientDispatcher) {
                            client.serverStream(InteropHarness.request("cancel-$i")).first().payload
                        }
                    }

                    unaryJobs.awaitAll().forEachIndexed { i, v -> assertThat(v).isEqualTo("unary:u-$i") }
                    streamJobs.awaitAll().forEachIndexed { i, list ->
                        assertThat(list).containsExactly("s-$i-0", "s-$i-1", "s-$i-2")
                    }
                    cancelJobs.awaitAll().forEachIndexed { i, first -> assertThat(first).isEqualTo("cancel-$i-0") }
                }
                withTimeout(InteropHarness.TIMEOUT) { allCancelsCleaned.await() }
                assertThat(cancelledCleanups.get()).isEqualTo(expectedCancels)
            }
        } finally {
            clientDispatcher.close()
            clientExecutor.shutdownAndAwait()
            serverExecutor.shutdownAndAwait()
        }
    }

    @Test
    fun `concurrent first access to lazy descriptors in isolated classloader succeeds`() = runBlocking<Unit> {
        val executor = Executors.newFixedThreadPool(8)
        val dispatcher = executor.asCoroutineDispatcher()
        val kotpbUrl = KotpbInteropServiceGrpcKt::class.java.protectionDomain.codeSource.location
        val parent = KotpbInteropServiceGrpcKt::class.java.classLoader
        val isolatedLoader = object : URLClassLoader(arrayOf(kotpbUrl), parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name.startsWith("com.example.dual_generator_interop.kotpb.")) {
                    findLoadedClass(name) ?: findClass(name).also { if (resolve) resolveClass(it) }
                } else {
                    super.loadClass(name, resolve)
                }
        }
        try {
            val holderClass = isolatedLoader.loadClass(KotpbInteropServiceGrpcKt::class.java.name)
            val gate = CompletableDeferred<Unit>()
            val jobs = (0 until 8).map {
                async(dispatcher) {
                    gate.await()
                    val svc = holderClass.getMethod("getServiceDescriptor").invoke(null)
                    val method = holderClass.getMethod("getUnaryMethod").invoke(null)
                    svc to method
                }
            }
            gate.complete(Unit)
            val results = withTimeout(InteropHarness.TIMEOUT) { jobs.awaitAll() }
            assertThat(results.map { it.first }.distinct()).hasSize(1)
            assertThat(results.map { it.second }.distinct()).hasSize(1)
        } finally {
            isolatedLoader.close()
            dispatcher.close()
            executor.shutdownAndAwait()
        }
    }

    private fun concurrentStreamBehavior(
        expectedCancels: Int,
        cancelledCleanups: AtomicInteger,
        allCancelsCleaned: CompletableDeferred<Unit>,
    ): InteropServerBehavior = object : InteropServerBehavior() {
        override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
            if (request.payload.startsWith("cancel-")) {
                try {
                    emit(InteropHarness.response("${request.payload}-0", 0))
                    awaitCancellation()
                } finally {
                    if (cancelledCleanups.incrementAndGet() == expectedCancels) {
                        allCancelsCleaned.complete(Unit)
                    }
                }
            } else {
                repeat(request.count) { i ->
                    emit(InteropHarness.response("${request.payload}-$i", i))
                }
            }
        }
    }

    private suspend fun verifyServerStreamCancellation(
        pairing: GeneratorPairing,
        takeCount: Int,
        useExternalCancel: Boolean,
    ) {
        val nextPermit = Channel<Unit>(Channel.RENDEZVOUS)
        val finallyRan = CompletableDeferred<Unit>()
        val completionCause = CompletableDeferred<Throwable?>()
        val emittedCount = AtomicInteger(0)

        val behavior = object : InteropServerBehavior() {
            override fun serverStream(request: InteropRequest): Flow<InteropResponse> = flow {
                try {
                    var i = 0
                    while (true) {
                        emittedCount.incrementAndGet()
                        emit(InteropHarness.response("${request.payload}-$i", i))
                        i++
                        nextPermit.receive()
                    }
                } finally {
                    finallyRan.complete(Unit)
                }
            }.onCompletion { cause -> completionCause.complete(cause) }
        }

        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val collected = collectAndCancel(
                flow = client.serverStream(InteropHarness.request("ss")),
                takeCount = takeCount,
                useExternalCancel = useExternalCancel,
            ) {
                nextPermit.send(Unit)
            }
            assertThat(collected.map { it.index }).containsExactlyElementsOf((0 until takeCount).toList())

            val cause = withTimeout(InteropHarness.TIMEOUT) {
                finallyRan.await()
                completionCause.await()
            }
            assertThat(cause).isInstanceOf(CancellationException::class.java)
            assertThat(emittedCount.get()).isEqualTo(takeCount)
        }
    }

    private suspend fun verifyBidiStreamCancellation(
        pairing: GeneratorPairing,
        takeCount: Int,
        useExternalCancel: Boolean,
    ) {
        val nextPermit = Channel<Unit>(Channel.RENDEZVOUS)
        val clientReqsCleanedUp = CompletableDeferred<Unit>()
        val serverFinallyRan = CompletableDeferred<Unit>()
        val serverCompletionCause = CompletableDeferred<Throwable?>()
        val emittedCount = AtomicInteger(0)

        val behavior = object : InteropServerBehavior() {
            override fun bidiStream(requests: Flow<InteropRequest>): Flow<InteropResponse> = flow {
                try {
                    var idx = 0
                    requests.collect { req ->
                        emittedCount.incrementAndGet()
                        emit(InteropHarness.response("bidi:${req.payload}", idx++))
                        nextPermit.receive()
                    }
                } finally {
                    serverFinallyRan.complete(Unit)
                }
            }.onCompletion { cause -> serverCompletionCause.complete(cause) }
        }

        InteropHarness.withInteropRig(pairing, behavior) { client ->
            val requestTrigger = Channel<Unit>(Channel.UNLIMITED)
            val requests = flow {
                try {
                    emit(InteropHarness.request("req-0"))
                    var n = 1
                    while (true) {
                        requestTrigger.receive()
                        emit(InteropHarness.request("req-${n++}"))
                    }
                } finally {
                    clientReqsCleanedUp.complete(Unit)
                }
            }

            val collected = collectAndCancel(
                flow = client.bidiStream(requests),
                takeCount = takeCount,
                useExternalCancel = useExternalCancel,
            ) {
                nextPermit.send(Unit)
                requestTrigger.send(Unit)
            }
            assertThat(collected.map { it.payload }).containsExactlyElementsOf(
                (0 until takeCount).map { "bidi:req-$it" },
            )

            val cause = withTimeout(InteropHarness.TIMEOUT) {
                clientReqsCleanedUp.await()
                serverFinallyRan.await()
                serverCompletionCause.await()
            }
            assertThat(cause).isInstanceOf(CancellationException::class.java)
            assertThat(emittedCount.get()).isEqualTo(takeCount)
        }
    }

    private suspend fun collectAndCancel(
        flow: Flow<InteropResponse>,
        takeCount: Int,
        useExternalCancel: Boolean,
        requestNext: suspend () -> Unit,
    ): List<InteropResponse> = coroutineScope {
        if (useExternalCancel) {
            val collected = mutableListOf<InteropResponse>()
            val received = Channel<InteropResponse>(Channel.UNLIMITED)
            val job = launch {
                flow.collect { received.send(it) }
            }
            try {
                repeat(takeCount) { idx ->
                    val item = withTimeout(InteropHarness.TIMEOUT) { received.receive() }
                    collected.add(item)
                    if (idx + 1 < takeCount) {
                        withTimeout(InteropHarness.TIMEOUT) { requestNext() }
                    }
                }
            } finally {
                job.cancelAndJoin()
            }
            collected
        } else {
            val collected = mutableListOf<InteropResponse>()
            if (takeCount == 1) {
                collected.add(withTimeout(InteropHarness.TIMEOUT) { flow.first() })
            } else {
                withTimeout(InteropHarness.TIMEOUT) {
                    flow.take(takeCount).collect { item ->
                        collected.add(item)
                        if (collected.size < takeCount) requestNext()
                    }
                }
            }
            collected
        }
    }

    private fun openRequestFlow(
        initialPayload: String,
        cleanedUp: CompletableDeferred<Unit>,
    ): Flow<InteropRequest> = flow {
        try {
            emit(InteropHarness.request(initialPayload))
            awaitCancellation()
        } finally {
            cleanedUp.complete(Unit)
        }
    }

    companion object {
        @JvmStatic
        fun standardPairings(): List<GeneratorPairing> = InteropHarness.standardPairings()

        @JvmStatic
        fun litePairings(): List<GeneratorPairing> = InteropHarness.litePairings()
    }
}
