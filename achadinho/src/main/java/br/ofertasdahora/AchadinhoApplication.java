package br.ofertasdahora;

import br.ofertasdahora.config.DotEnv;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class AchadinhoApplication {
    public static void main(String[] args) {
        // O Prisma grava as datas em UTC numa coluna sem fuso; o Java inteiro em UTC lê e grava igual.
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        // Mesmo .env do sistema em Node, para as credenciais e chaves continuarem valendo.
        DotEnv.carregar();
        if (System.getProperty("JWT_SECRET") == null) {
            System.err.println("JWT_SECRET não definido no .env. Defina uma chave longa e aleatória e reinicie.");
            System.exit(1);
        }
        SpringApplication.run(AchadinhoApplication.class, args);
    }
}
