package dev.minipaas.demo;

import java.net.InetAddress;
import java.time.Instant;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@RestController
public class DemoApplication {

    private final Instant startedAt = Instant.now();

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }

    @GetMapping("/")
    public String hello() throws Exception {
        return "Hello from MiniPaaS demo-app!\n"
                + "pod: " + InetAddress.getLocalHost().getHostName() + "\n"
                + "java: " + System.getProperty("java.version") + "\n"
                + "started: " + startedAt + "\n";
    }
}
