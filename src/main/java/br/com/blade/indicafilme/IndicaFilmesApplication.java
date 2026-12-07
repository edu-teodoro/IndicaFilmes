package br.com.blade.indicafilme;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class IndicaFilmesApplication {
    public static void main(String[] args) {
        SpringApplication.run(IndicaFilmesApplication.class, args);
    }
}