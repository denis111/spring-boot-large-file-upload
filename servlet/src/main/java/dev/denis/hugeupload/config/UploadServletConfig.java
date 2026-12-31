package dev.denis.hugeupload.config;

import dev.denis.hugeupload.api.ProblemDetailsWriter;
import dev.denis.hugeupload.api.StreamingUploadServlet;
import dev.denis.hugeupload.service.StreamingUploadService;
import dev.denis.hugeupload.service.UploadConcurrencyGate;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Registers the streaming upload endpoint as its own servlet, mapped to the exact path
 * {@code /api/upload}.
 *
 * <p><strong>Why a separate servlet rather than a {@code @RestController}.</strong> Spring MVC parses
 * any {@code multipart/form-data} request before a handler runs: {@code DispatcherServlet} checks its
 * {@code MultipartResolver}, which hands the body to the servlet container and spools every part to
 * memory or a temp file. Removing {@code MultipartFile} from the handler signature does not change
 * that — the parse is triggered by the request's content type, not by the parameter types.
 * {@code request.getInputStream()} afterwards is empty.
 *
 * <p>An exact-path servlet registration takes priority over {@code DispatcherServlet}'s {@code /}
 * mapping, so requests to {@code /api/upload} never enter {@code DispatcherServlet} and the multipart
 * resolver never sees them. The rest of the application keeps normal Spring MVC multipart support.
 * This servlet is registered without a {@code MultipartConfigElement}, and it only ever calls
 * {@code request.getInputStream()} — it never calls {@code getParameter} or {@code getPart}, which
 * are the calls that would make Tomcat parse the body itself.
 *
 * <p>The alternative — disabling {@code spring.servlet.multipart.enabled} globally — works too, at
 * the cost of removing multipart support from every other controller in the application.
 */
@Configuration(proxyBeanMethods = false)
public class UploadServletConfig {

    /** The one path handled by the streaming servlet; everything else stays with Spring MVC. */
    public static final String UPLOAD_PATH = "/api/upload";

    @Bean
    ServletRegistrationBean<StreamingUploadServlet> streamingUploadServlet(
            StreamingUploadService uploads,
            UploadConcurrencyGate gate,
            ProblemDetailsWriter problems,
            JsonMapper jsonMapper) {
        StreamingUploadServlet servlet = new StreamingUploadServlet(uploads, gate, problems, jsonMapper);
        ServletRegistrationBean<StreamingUploadServlet> registration =
                new ServletRegistrationBean<>(servlet, UPLOAD_PATH);
        registration.setName("streamingUploadServlet");
        registration.setLoadOnStartup(1);
        return registration;
    }

    /**
     * Sets an explicit per-read stall timeout for request bodies.
     *
     * <p>Tomcat's default ({@code disableUploadTimeout=true}) makes upload reads use the general
     * connection timeout; this customizer turns on the dedicated upload timeout instead. A read
     * that receives no bytes for {@code upload.read-stall-timeout} throws an {@code IOException},
     * which releases the worker thread, the upload permit and the partial file. This is separate
     * from {@code upload.max-duration}, which bounds a trickling client that keeps every individual
     * read alive but never finishes.
     */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> uploadStallTimeoutCustomizer(
            UploadProperties properties) {
        int stallTimeoutMillis = Math.toIntExact(properties.readStallTimeout().toMillis());
        return factory -> factory.addConnectorCustomizers(connector -> {
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol) {
                protocol.setDisableUploadTimeout(false);
                protocol.setConnectionUploadTimeout(stallTimeoutMillis);
            }
        });
    }
}
