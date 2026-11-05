package br.ofertasdahora.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Lê o arquivo .env (achadinho\.env; se não existir, apps\api\.env do sistema em Node) e coloca cada
 * variável em System properties, sem sobrescrever o que já veio do ambiente. Assim o Spring resolve
 * ${JWT_SECRET} etc. do mesmo jeito que o dotenv fazia.
 */
public final class DotEnv {
    private DotEnv() {}

    public static Path raiz() {
        // Pasta achadinho. O OfertasDaHora.exe informa em -Dachadinho.raiz; pelo .bat é a pasta em que ele roda (cwd).
        String r = System.getProperty("achadinho.raiz");
        return (r == null || r.isBlank() ? Path.of("") : Path.of(r)).toAbsolutePath().normalize();
    }

    public static void carregar() {
        List<Path> candidatos = List.of(raiz().resolve(".env"), raiz().resolve("../apps/api/.env"));
        for (Path p : candidatos) {
            if (!Files.isRegularFile(p)) continue;
            try {
                for (String linha : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                    String l = linha.strip();
                    if (l.isEmpty() || l.startsWith("#")) continue;
                    int i = l.indexOf('=');
                    if (i <= 0) continue;
                    String chave = l.substring(0, i).strip();
                    String valor = l.substring(i + 1).strip();
                    if ((valor.startsWith("\"") && valor.endsWith("\"")) || (valor.startsWith("'") && valor.endsWith("'"))) {
                        valor = valor.substring(1, valor.length() - 1);
                    }
                    if (System.getenv(chave) == null && System.getProperty(chave) == null && !valor.isEmpty()) {
                        System.setProperty(chave, valor);
                    }
                }
                System.out.println("Configuração lida de " + p.normalize());
            } catch (IOException e) {
                System.err.println("Não consegui ler " + p + ": " + e.getMessage());
            }
            return;
        }
        System.err.println("Nenhum .env encontrado (achadinho\\.env ou apps\\api\\.env).");
    }

    /** Variável de ambiente ou do .env. */
    public static String get(String chave) {
        String v = System.getenv(chave);
        if (v == null || v.isBlank()) v = System.getProperty(chave);
        return (v == null || v.isBlank()) ? null : v;
    }

    public static String get(String chave, String padrao) {
        String v = get(chave);
        return v == null ? padrao : v;
    }
}
