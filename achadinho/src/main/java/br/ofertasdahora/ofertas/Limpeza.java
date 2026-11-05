package br.ofertasdahora.ofertas;

import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

/**
 * Limpeza da base a cada 5 dias (de madrugada, depois do backup): apaga histórico, envios enviados/falhos,
 * conversas, sessões e códigos vencidos, entradas/saídas de grupo com mais de 90 dias e logs antigos.
 * O envio que impede repetir produto fica pelo menos repeatAfterDays; com "nunca repetir" (0) não sai.
 * O rodízio de termos conta as rodadas no AutomationLog: antes de apagar, a contagem vai para a linha CURSOR.
 */
@Service
public class Limpeza {
    public static final int A_CADA_DIAS = 5;
    private static final int MANTER_DIAS = 5;
    private static final int EVENTOS_DIAS = 90;
    private static final long DIA = 86_400_000L;
    private static final long LOG_MAX = 5L * 1024 * 1024, LOG_MANTER = 1024 * 1024;
    private final Db db;

    public Limpeza(Db db) { this.db = db; }

    /** Rodadas já apagadas (linha CURSOR) + as que ainda estão no log: posição do rodízio. */
    public int rodadas(String automationId) {
        long n = db.numero("SELECT count(*) FROM \"AutomationLog\" WHERE \"automationId\" = :p0 AND action IN ('RUN','GENERATE_JOBS')", automationId);
        Map<String, Object> cur = db.um("SELECT \"metadataJson\" FROM \"AutomationLog\" WHERE \"automationId\" = :p0 AND action = 'CURSOR' LIMIT 1", automationId).orElse(null);
        Double off = cur == null ? null : Texto.numero(Texto.mapa(cur.get("metadataJson")).get("offset"));
        return (int) n + (off == null ? 0 : off.intValue());
    }

    public Instant ultima() {
        return db.um("SELECT \"createdAt\" FROM \"AutomationLog\" WHERE action = 'CLEANUP' AND status = 'OK' ORDER BY \"createdAt\" DESC LIMIT 1").map(r -> (Instant) r.get("createdAt")).orElse(null);
    }

    public boolean naHora() {
        Instant last = ultima();
        return last == null || System.currentTimeMillis() - last.toEpochMilli() >= A_CADA_DIAS * DIA - 6 * 3_600_000L; // folga: roda na mesma madrugada
    }

    public Map<String, Object> executa() {
        long now = System.currentTimeMillis();
        Instant cutoff = Instant.ofEpochMilli(now - MANTER_DIAS * DIA);
        Map<String, Object> out = new LinkedHashMap<>();
        // 1) Posição do rodízio: guarda quantas rodadas vão ser apagadas de cada automação.
        for (Map<String, Object> r : db.lista("SELECT \"automationId\", count(*) AS n FROM \"AutomationLog\" WHERE action IN ('RUN','GENERATE_JOBS') AND \"createdAt\" < :p0 AND \"automationId\" IS NOT NULL GROUP BY \"automationId\"", cutoff)) {
            String id = (String) r.get("automationId");
            int n = ((Number) r.get("n")).intValue();
            Map<String, Object> cur = db.um("SELECT id, \"metadataJson\" FROM \"AutomationLog\" WHERE \"automationId\" = :p0 AND action = 'CURSOR' LIMIT 1", id).orElse(null);
            Double off = cur == null ? null : Texto.numero(Texto.mapa(cur.get("metadataJson")).get("offset"));
            int offset = (off == null ? 0 : off.intValue()) + n;
            if (cur != null) db.atualiza("AutomationLog", (String) cur.get("id"), Map.of("metadataJson", Map.of("offset", offset)));
            else db.insere("AutomationLog", Map.of("automationId", id, "action", "CURSOR", "status", "OK", "message", "Posição do rodízio de termos (rodadas já apagadas pela limpeza).", "metadataJson", Map.of("offset", offset), "createdAt", Instant.now()));
        }
        // 2) Histórico (menos CURSOR e a última limpeza).
        out.put("logs", db.executa("DELETE FROM \"AutomationLog\" WHERE \"createdAt\" < :p0 AND action NOT IN ('CURSOR','CLEANUP')", cutoff));
        db.executa("DELETE FROM \"AutomationLog\" WHERE action = 'CLEANUP' AND \"createdAt\" < :p0", cutoff);
        // 3) Envios. O histórico que impede repetir é POR GRUPO e vale para todas as automações que mandam para ele,
        // então o prazo é o MAIOR "repetir após" entre todas; se alguma usa "nunca repetir" (0), nenhum envio feito sai.
        // Falhas saem depois de 5 dias de qualquer jeito (não bloqueiam repetição).
        int maior = MANTER_DIAS;
        boolean nunca = false;
        for (Map<String, Object> a : db.lista("SELECT \"scheduleJson\" FROM \"Automation\"")) {
            Double raw = Texto.numero(Texto.mapa(a.get("scheduleJson")).get("repeatAfterDays"));
            int repeat = raw != null && raw >= 0 ? raw.intValue() : 3;
            if (repeat == 0) nunca = true; else maior = Math.max(maior, repeat);
        }
        int jobs = db.executa("DELETE FROM \"PromotionJob\" WHERE status = 'FAILED' AND \"createdAt\" < :p0", cutoff);
        if (!nunca) jobs += db.executa("DELETE FROM \"PromotionJob\" WHERE status = 'SENT' AND \"createdAt\" < :p0", Instant.ofEpochMilli(now - maior * DIA));
        out.put("jobs", jobs);
        // 4) Conversas do atendimento. 5) Sessões e códigos vencidos. 5b) Eventos de grupo e remoções antigas.
        out.put("conversations", db.executa("DELETE FROM \"CustomerRequest\" WHERE \"createdAt\" < :p0", cutoff));
        out.put("sessions", db.executa("DELETE FROM \"Session\" WHERE \"expiresAt\" < :p0", Instant.now()));
        out.put("codes", db.executa("DELETE FROM \"OAuthState\" WHERE \"expiresAt\" < :p0 OR \"consumedAt\" IS NOT NULL", Instant.now()));
        Instant evCut = Instant.ofEpochMilli(now - EVENTOS_DIAS * DIA);
        out.put("memberEvents", db.executa("DELETE FROM \"GroupMemberEvent\" WHERE at < :p0", evCut));
        out.put("blocks", db.executa("DELETE FROM \"GroupBlock\" WHERE at < :p0", evCut));
        // 6) Arquivos.
        out.put("files", limpaLogsPg(cutoff) + cortaLogs());
        out.put("dryRun", false);
        String msg = "Limpeza: " + out.get("logs") + " registro(s) de automação, " + jobs + " envio(s), " + out.get("conversations") + " mensagem(ns) de clientes, "
                + ((Integer) out.get("sessions") + (Integer) out.get("codes")) + " sessão(ões)/código(s), " + out.get("files") + " arquivo(s) de log.";
        db.insere("AutomationLog", Map.of("action", "CLEANUP", "status", "OK", "message", msg, "metadataJson", out, "createdAt", Instant.now()));
        return out;
    }

    private static Path pgLogDir() {
        List<Path> dirs = new ArrayList<>();
        String env = System.getenv("PGSQL_DIR");
        if (env != null) dirs.add(Path.of(env));
        dirs.add(DotEnv.raiz().resolve("../../pgsql").normalize());
        dirs.add(DotEnv.raiz().resolve("../pgsql").normalize());
        for (Path d : dirs) { Path l = d.resolve("data/log"); if (Files.isDirectory(l)) return l; }
        return null;
    }

    private static int limpaLogsPg(Instant cutoff) {
        Path dir = pgLogDir();
        if (dir == null) return 0;
        int n = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                String f = p.getFileName().toString();
                if (!f.matches("postgresql-.*\\.log")) continue;
                try { if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) { Files.delete(p); n++; } } catch (IOException ignorado) { }
            }
        } catch (IOException ignorado) { }
        return n;
    }

    /** Logs do sistema grandes ficam só com o último 1 MB. */
    private static int cortaLogs() {
        Path dir = DotEnv.raiz().resolve("../logs").normalize();
        if (!Files.isDirectory(dir)) return 0;
        int n = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                String nome = p.getFileName().toString();
                // java.log fica aberto pelo vigia (Lancador, do OfertasDaHora.exe), que já gira ele a cada vez que liga o sistema.
                if (!nome.endsWith(".log") || nome.startsWith("java")) continue;
                try {
                    long size = Files.size(p);
                    if (size <= LOG_MAX) continue;
                    byte[] buf = new byte[(int) LOG_MANTER];
                    try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "r")) { f.seek(size - LOG_MANTER); f.readFully(buf); }
                    int nl = 0; while (nl < buf.length && buf[nl] != '\n') nl++;
                    if (nl >= buf.length) nl = -1; // trecho sem quebra de linha: guarda tudo (antes dava índice negativo)
                    byte[] cab = ("--- log cortado pela limpeza em " + Instant.now() + " ---\n").getBytes(StandardCharsets.UTF_8);
                    byte[] out = new byte[cab.length + buf.length - nl - 1];
                    System.arraycopy(cab, 0, out, 0, cab.length);
                    System.arraycopy(buf, nl + 1, out, cab.length, buf.length - nl - 1);
                    Files.write(p, out);
                    Files.setLastModifiedTime(p, FileTime.from(Instant.now()));
                    n++;
                } catch (IOException | RuntimeException ignorado) { /* em uso (ou estranho): tenta na próxima, sem derrubar a limpeza */ }
            }
        } catch (IOException ignorado) { }
        return n;
    }
}
