package io.enterprisemcp;

import io.enterprisemcp.runtime.ConnectorCatalogCheck;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PublisherApplication {
    public static void main(String[] args) {
        if (args.length > 0 && "check-connectors".equals(args[0])) {
            System.exit(ConnectorCatalogCheck.run(Arrays.copyOfRange(args, 1, args.length), System.out));
            return;
        }
        SpringApplication.run(PublisherApplication.class, args);
    }
}
