package br.ofertasdahora.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Conexão com o PostgreSQL a partir do DATABASE_URL (formato postgresql://usuario:senha@host:porta/banco).
 * No Windows a senha fica criptografada em apps\api\.db-secret (DPAPI) e é aberta por tools\db-senha.ps1,
 * exatamente como o sistema em Node fazia; sem o arquivo vale a senha da URL.
 */
@Configuration
public class BancoConfig {

    @Bean
    public DataSource dataSource() {
        URI url = URI.create(DotEnv.get("DATABASE_URL", "postgresql://postgres@localhost:5432/achadinhopro"));
        String usuario = "postgres", senha = null;
        if (url.getUserInfo() != null) {
            String[] partes = url.getUserInfo().split(":", 2);
            usuario = URLDecoder.decode(partes[0], StandardCharsets.UTF_8);
            if (partes.length > 1) senha = URLDecoder.decode(partes[1], StandardCharsets.UTF_8);
        }
        String secreta = senhaDoWindows();
        if (secreta != null) senha = secreta;
        int porta = url.getPort() > 0 ? url.getPort() : 5432;
        String banco = url.getPath().replaceFirst("^/", "");

        HikariDataSource ds = new HikariDataSource();
        // stringtype=unspecified: texto vira o enum ("UserRole") ou jsonb da coluna sem precisar de cast no SQL.
        ds.setJdbcUrl("jdbc:postgresql://" + url.getHost() + ":" + porta + "/" + banco + "?stringtype=unspecified");
        ds.setUsername(usuario);
        ds.setPassword(senha);
        // Cada conexão aberta é um processo do PostgreSQL: até 4 (as consultas são curtas), só 1 parada esperando,
        // e as que sobram fecham após 1 min sem uso. Antes eram 8 sempre abertas.
        ds.setMaximumPoolSize(4);
        ds.setMinimumIdle(1);
        ds.setIdleTimeout(TimeUnit.MINUTES.toMillis(1));
        ds.setConnectionTimeout(TimeUnit.SECONDS.toMillis(30));
        // Igual ao Prisma: o Postgres portátil está em America/Sao_Paulo, mas tudo é gravado/lido em UTC.
        ds.setConnectionInitSql("SET TIME ZONE 'UTC'");
        return ds;
    }

    /** Senha guardada pelo tools\db-senha.ps1 (só abre no mesmo usuário do Windows que a gravou). */
    private static String senhaDoWindows() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return null;
        Path raiz = DotEnv.raiz();
        Path arquivo = raiz.resolve("../apps/api/.db-secret").normalize();
        Path script = raiz.resolve("../tools/db-senha.ps1").normalize();
        if (!Files.isRegularFile(arquivo) || !Files.isRegularFile(script)) return null;
        try {
            Process p = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", script.toString(), "get").redirectErrorStream(false).start();
            String saida = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            String erro = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0 || saida.isEmpty()) {
                throw new IllegalStateException("Não consegui abrir a senha do banco (apps/api/.db-secret): "
                        + (erro.isEmpty() ? "arquivo inválido" : erro.substring(0, Math.min(200, erro.length())))
                        + ". Ela só abre no mesmo usuário do Windows que a gravou.");
            }
            return saida;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("Não consegui abrir a senha do banco: " + e.getMessage(), e);
        }
    }
}
