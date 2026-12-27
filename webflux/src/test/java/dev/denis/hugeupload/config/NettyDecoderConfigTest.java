package dev.denis.hugeupload.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.reactor.netty.NettyReactiveWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.util.unit.DataSize;
import reactor.netty.http.server.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NettyDecoderConfigTest {

    @Test
    @DisplayName("passes upload.decoder-chunk-size through to the Reactor Netty decoder")
    @SuppressWarnings("deprecation")
    void configuresDecoderChunkSize() {
        NettyReactiveWebServerFactory factory = new NettyReactiveWebServerFactory();
        customizer(DataSize.ofKilobytes(256)).customize(factory);

        assertThat(factory.getServerCustomizers()).hasSize(1);
        HttpServer server = factory.getServerCustomizers().iterator().next().apply(HttpServer.create());

        assertThat(server.configuration().decoder().maxChunkSize()).isEqualTo(256 * 1024);
    }

    @Test
    @DisplayName("rejects non-positive decoder chunk sizes")
    void rejectsNonPositiveChunkSize() {
        assertThatThrownBy(() -> customizer(DataSize.ofBytes(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.decoder-chunk-size");

        assertThatThrownBy(() -> customizer(DataSize.ofBytes(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.decoder-chunk-size");
    }

    @Test
    @DisplayName("rejects decoder chunk sizes above the 16MB ceiling")
    void rejectsOversizedChunkSize() {
        assertThatThrownBy(() -> customizer(DataSize.ofMegabytes(17)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.decoder-chunk-size");
    }

    private static WebServerFactoryCustomizer<NettyReactiveWebServerFactory> customizer(DataSize chunkSize) {
        UploadProperties properties = new UploadProperties(
                "target/test-storage",
                DataSize.ofGigabytes(5),
                DataSize.ofKilobytes(64),
                chunkSize,
                true);
        return new NettyDecoderConfig().decoderChunkSizeCustomizer(properties);
    }
}
