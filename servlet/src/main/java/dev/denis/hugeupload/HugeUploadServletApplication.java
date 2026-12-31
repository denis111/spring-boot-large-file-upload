package dev.denis.hugeupload;

import dev.denis.hugeupload.config.UploadProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * Companion project for the article
 * <em>"Streaming Large File Uploads in Java Without Killing Your Server — Part 2"</em>.
 *
 * <p>The same guarantees as the WebFlux module, on the servlet stack: the upload body is read as a
 * blocking stream and written to disk as it arrives. Run it with a small heap to see the point:
 * <pre>./mvnw -pl servlet package
 * java -Xmx256m -jar servlet/target/servlet-0.1.0-SNAPSHOT.jar</pre>
 * and then push a file at it that is several times larger than that heap.
 */
@SpringBootApplication
@EnableConfigurationProperties(UploadProperties.class)
public class HugeUploadServletApplication {

    public static void main(String[] args) {
        SpringApplication.run(HugeUploadServletApplication.class, args);
    }
}
