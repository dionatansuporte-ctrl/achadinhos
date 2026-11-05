package br.ofertasdahora.web;

import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.db.Db;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Tela Backup: lista, cria (tools\backup.ps1), baixa e apaga os zips de backups\. */
@RestController
@Service
public class BackupsController {
    private static final Pattern NOME = Pattern.compile("^ofertasdahora-\\d{12}-(manual|auto)\\.zip$");
    private final Db db;
    private final Path dir = DotEnv.raiz().resolve("../backups").normalize();
    private final Path script = DotEnv.raiz().resolve("../tools/backup.ps1").normalize();

    public BackupsController(Db db) { this.db = db; }

    public List<Map<String, Object>> lista() {
        if (!Files.isDirectory(dir)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                String f = p.getFileName().toString();
                if (!NOME.matcher(f).matches()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("file", f); m.put("size", Files.size(p)); m.put("createdAt", Files.getLastModifiedTime(p).toInstant());
                m.put("kind", f.endsWith("-auto.zip") ? "auto" : "manual");
                out.add(m);
            }
        } catch (IOException e) { return List.of(); }
        out.sort((a, b) -> ((Instant) b.get("createdAt")).compareTo((Instant) a.get("createdAt")));
        return out;
    }

    /** Gera um backup rodando tools\backup.ps1 (o mesmo do menu). Devolve o zip criado. */
    public synchronized Map<String, Object> cria(String tipo) {
        if (!Files.isRegularFile(script)) throw new IllegalStateException("Não achei tools\\backup.ps1.");
        Path saidaArq = null;
        try {
            // A saída vai para um arquivo: lendo direto do processo, o prazo de 20 min nunca valia (a leitura travava antes).
            saidaArq = Files.createTempFile("ofertasdahora-backup-", ".txt");
            Process p = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script.toString(), tipo)
                    .redirectErrorStream(true).redirectOutput(saidaArq.toFile()).start();
            if (!p.waitFor(20, TimeUnit.MINUTES)) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); throw new IllegalStateException("O backup demorou demais e foi interrompido."); }
            String saida = Files.readString(saidaArq, StandardCharsets.UTF_8);
            if (p.exitValue() != 0) throw new IllegalStateException(saida.lines().filter(l -> l.contains("FALHOU")).findFirst().orElse("Falha no backup: " + saida.strip()).replace("  FALHOU: ", ""));
            String nome = saida.lines().filter(l -> l.contains("Pronto: backups\\")).map(l -> l.replaceAll(".*backups\\\\(\\S+\\.zip).*", "$1")).findFirst().orElse(null);
            if (nome == null) throw new IllegalStateException("O backup terminou sem informar o arquivo: " + saida.strip());
            return lista().stream().filter(b -> nome.equals(b.get("file"))).findFirst().orElseThrow(() -> new IllegalStateException("Backup não encontrado depois de criado."));
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("Não consegui rodar o backup: " + e.getMessage());
        } finally {
            if (saidaArq != null) { try { Files.deleteIfExists(saidaArq); } catch (IOException ignorado) { } }
        }
    }

    private Path caminho(String file) {
        if (!NOME.matcher(file).matches()) throw ErroHttp.naoEncontrado("Nome de backup inválido.");
        Path p = dir.resolve(file);
        if (!Files.isRegularFile(p)) throw ErroHttp.naoEncontrado("Backup não encontrado.");
        return p;
    }

    @GetMapping("/api/backups")
    public Map<String, Object> quadro(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        List<Map<String, Object>> backups = lista();
        Instant lastAuto = backups.stream().filter(b -> "auto".equals(b.get("kind"))).map(b -> (Instant) b.get("createdAt")).max(Comparator.naturalOrder()).orElse(null);
        Map<String, Object> err = null;
        try {
            err = db.um("SELECT * FROM \"AutomationLog\" WHERE action IN ('BACKUP','CLEANUP') AND status = 'ERROR' AND \"automationId\" IS NULL AND \"createdAt\" > :p0 ORDER BY \"createdAt\" DESC LIMIT 1",
                    lastAuto == null ? Instant.EPOCH : lastAuto).orElse(null);
        } catch (RuntimeException ignorado) { }
        DateTimeFormatter f = DateTimeFormatter.ofPattern("dd/MM/yyyy, HH:mm:ss").withZone(ZoneId.of("America/Sao_Paulo"));
        boolean stale = lastAuto == null || Instant.now().toEpochMilli() - lastAuto.toEpochMilli() > 2 * 86_400_000L;
        String alert = err != null ? "O backup automático falhou em " + f.format((Instant) err.get("createdAt")) + ": " + err.get("message")
                : stale ? (lastAuto != null ? "O último backup automático é de " + f.format(lastAuto) + ". Ele roda de madrugada (3h às 6h) e só sai com o computador ligado."
                : "Ainda não saiu nenhum backup automático. Ele roda de madrugada (3h às 6h) e só sai com o computador ligado.") : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dir", dir.toString()); out.put("backups", backups); out.put("lastAuto", lastAuto); out.put("alert", alert);
        return out;
    }

    @PostMapping("/api/backups")
    public ResponseEntity<Map<String, Object>> criar(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        try { return ResponseEntity.status(201).body(cria("manual")); }
        catch (IllegalStateException e) { throw new ErroHttp(500, e.getMessage()); }
    }

    @GetMapping("/api/backups/{file}")
    public ResponseEntity<FileSystemResource> baixa(@PathVariable String file, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Path p = caminho(file);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file + "\"").header(HttpHeaders.CONTENT_TYPE, "application/zip").body(new FileSystemResource(p));
    }

    @DeleteMapping("/api/backups/{file}")
    public Map<String, Object> apaga(@PathVariable String file, HttpServletRequest req) throws IOException {
        Usuario.de(req).exigeAdmin();
        Files.delete(caminho(file));
        return Map.of("ok", true);
    }
}
