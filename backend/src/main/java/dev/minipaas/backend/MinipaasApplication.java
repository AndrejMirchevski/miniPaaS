package dev.minipaas.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MinipaasApplication {

    public static void main(String[] args) {
        SpringApplication.run(MinipaasApplication.class, args);
    }
}
