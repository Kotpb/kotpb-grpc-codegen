package io.github.kotpb.e2e;

import com.example.dual_generator_interop.InteropRequest;
import com.example.dual_generator_interop.InteropResponse;
import com.example.dual_generator_proto2.Proto2InteropProto;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServiceDescriptor;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCalls;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class DualGeneratorJavaCallerTest {
    @Test
    @SuppressWarnings("deprecation")
    void outerObjectAndStubConstructorsExposeUpstreamMatchingJavaSignatures() {
        ServiceDescriptor kotpbSvc =
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getServiceDescriptor();
        ServiceDescriptor upstreamSvc =
            com.example.dual_generator_interop.InteropServiceGrpcKt.getServiceDescriptor();
        assertThat(kotpbSvc.getName()).isEqualTo(upstreamSvc.getName());
        assertThat(kotpbSvc.getMethods().stream().map(MethodDescriptor::getFullMethodName).toList())
            .containsExactlyElementsOf(
                upstreamSvc.getMethods().stream().map(MethodDescriptor::getFullMethodName).toList()
            );

        assertThat(com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.InteropServiceCoroutineStub.getServiceDescriptor())
            .isSameAs(kotpbSvc);
        assertThat(com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.InteropServiceCoroutineImplBase.getServiceDescriptor())
            .isSameAs(kotpbSvc);

        List<MethodDescriptor<?, ?>> kotpbMethods = List.of(
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getUnaryMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getSafeUnaryMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getIdempotentUnaryMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getServerStreamMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getClientStreamMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getBidiStreamMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getCrossFileNestedMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getEmptyPingMethod(),
            com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getLegacyUnaryMethod(),
            com.example.dual_generator_interop.kotpb.Proto2InteropServiceGrpcKt.getCheckRecordMethod()
        );
        List<MethodDescriptor<?, ?>> upstreamMethods = List.of(
            com.example.dual_generator_interop.InteropServiceGrpcKt.getUnaryMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getSafeUnaryMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getIdempotentUnaryMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getServerStreamMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getClientStreamMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getBidiStreamMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getCrossFileNestedMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getEmptyPingMethod(),
            com.example.dual_generator_interop.InteropServiceGrpcKt.getLegacyUnaryMethod(),
            com.example.dual_generator_proto2.Proto2InteropServiceGrpcKt.getCheckRecordMethod()
        );
        for (int i = 0; i < kotpbMethods.size(); i++) {
            assertThat(kotpbMethods.get(i).getFullMethodName())
                .isEqualTo(upstreamMethods.get(i).getFullMethodName());
            assertThat(kotpbMethods.get(i).getType())
                .isEqualTo(upstreamMethods.get(i).getType());
        }

        String channelName = InProcessServerBuilder.generateName();
        ManagedChannel dummyChannel = InProcessChannelBuilder.forName(channelName).directExecutor().build();
        try {
            var kotpbOneArg =
                new com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.InteropServiceCoroutineStub(dummyChannel);
            var kotpbTwoArg =
                new com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.InteropServiceCoroutineStub(
                    dummyChannel,
                    CallOptions.DEFAULT
                );
            var upstreamOneArg =
                new com.example.dual_generator_interop.InteropServiceGrpcKt.InteropServiceCoroutineStub(dummyChannel);
            var kotpbProto2OneArg =
                new com.example.dual_generator_interop.kotpb.Proto2InteropServiceGrpcKt.Proto2InteropServiceCoroutineStub(
                    dummyChannel
                );

            assertThat(kotpbOneArg.getCallOptions()).isEqualTo(upstreamOneArg.getCallOptions());
            assertThat(kotpbTwoArg.getCallOptions()).isEqualTo(CallOptions.DEFAULT);
            assertThat(kotpbProto2OneArg.getCallOptions()).isEqualTo(CallOptions.DEFAULT);
            assertThat(Proto2InteropProto.getDescriptor().findServiceByName("Proto2InteropService")).isNotNull();
        } finally {
            dummyChannel.shutdownNow();
            try {
                assertThat(dummyChannel.awaitTermination(InteropHarness.TERMINATION_SECONDS, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    @Test
    void javaCallerCanInvokeKotlinServersUsingKotpbStaticMethodDescriptors() throws Exception {
        String upstreamServerName = InProcessServerBuilder.generateName();
        Server upstreamServer = InProcessServerBuilder.forName(upstreamServerName)
            .directExecutor()
            .addService(InteropHarness.defaultServer(Generator.UPSTREAM))
            .build()
            .start();
        ManagedChannel upstreamChannel = InProcessChannelBuilder.forName(upstreamServerName).directExecutor().build();

        String kotpbServerName = InProcessServerBuilder.generateName();
        Server kotpbServer = InProcessServerBuilder.forName(kotpbServerName)
            .directExecutor()
            .addService(InteropHarness.defaultServer(Generator.KOTPB))
            .build()
            .start();
        ManagedChannel kotpbChannel = InProcessChannelBuilder.forName(kotpbServerName).directExecutor().build();

        try {
            InteropRequest req = InteropRequest.newBuilder().setPayload("from-java").setCount(1).build();
            InteropResponse fromUpstream = ClientCalls.blockingUnaryCall(
                upstreamChannel,
                com.example.dual_generator_interop.kotpb.InteropServiceGrpcKt.getUnaryMethod(),
                CallOptions.DEFAULT,
                req
            );
            InteropResponse fromKotpb = ClientCalls.blockingUnaryCall(
                kotpbChannel,
                com.example.dual_generator_interop.InteropServiceGrpcKt.getUnaryMethod(),
                CallOptions.DEFAULT,
                req
            );
            assertThat(fromUpstream.getPayload()).isEqualTo("unary:from-java");
            assertThat(fromKotpb.getPayload()).isEqualTo("unary:from-java");
        } finally {
            upstreamChannel.shutdownNow();
            kotpbChannel.shutdownNow();
            upstreamServer.shutdownNow();
            kotpbServer.shutdownNow();
            assertThat(upstreamChannel.awaitTermination(InteropHarness.TERMINATION_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(kotpbChannel.awaitTermination(InteropHarness.TERMINATION_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(upstreamServer.awaitTermination(InteropHarness.TERMINATION_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(kotpbServer.awaitTermination(InteropHarness.TERMINATION_SECONDS, TimeUnit.SECONDS)).isTrue();
        }
    }
}
