package br.ofertasdahora.ofertas;

import br.ofertasdahora.cupons.Cupons;
import br.ofertasdahora.cupons.ImportacaoCupons;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.web.BackupsController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agendador: a cada minuto dispara as automações ativas dentro da janela cujo último RUN já passou de
 * everyMinutes, os listões de cupom, e de madrugada (3h–6h SP) o backup automático e a limpeza.
 */
@Service
public class Agendador {
    private static final Logger log = LoggerFactory.getLogger(Agendador.class);
    private final Db db;
    private final Automacoes automacoes;
    private final Cupons cupons;
    private final ImportacaoCupons importacao;
    private final BackupsController backups;
    private final Limpeza limpeza;
    private final AtomicBoolean rodando = new AtomicBoolean(false);
    private final AtomicBoolean backupRodando = new AtomicBoolean(false);
    private volatile long backupFalhouEm = 0;

    public Agendador(Db db, Automacoes automacoes, Cupons cupons, ImportacaoCupons importacao, BackupsController backups, Limpeza limpeza) {
        this.db = db; this.automacoes = automacoes; this.cupons = cupons; this.importacao = importacao; this.backups = backups; this.limpeza = limpeza;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 5_000)
    public void tick() {
        if (!rodando.compareAndSet(false, true)) return;
        try {
            Thread.startVirtualThread(this::backupAutomatico); // leva minutos: não segura as automações
            Instant now = Instant.now();
            try { listoes(now); } catch (RuntimeException e) { log.error("[cupons] falha no tick: {}", e.getMessage()); }
            for (Map<String, Object> a : db.lista("SELECT * FROM \"Automation\" WHERE status = 'ACTIVE'")) {
                Map<String, Object> s = Texto.mapa(a.get("scheduleJson"));
                Double every = Texto.positivo(s.get("everyMinutes"));
                if (every == null) continue;
                int minutes = Agenda.minutosDoDia(now, Texto.str(a.get("timezone")));
                if (!Agenda.naJanela(minutes, Texto.str(s.get("startTime")), Texto.str(s.get("endTime")))) continue;
                Instant last = db.um("SELECT \"createdAt\" FROM \"AutomationLog\" WHERE \"automationId\" = :p0 AND action = 'RUN' ORDER BY \"createdAt\" DESC LIMIT 1", a.get("id")).map(r -> (Instant) r.get("createdAt")).orElse(null);
                if (last != null && now.toEpochMilli() - last.toEpochMilli() < every.longValue() * 60_000 - 30_000) continue; // tolerância de 30 s
                try {
                    Double perRun = Texto.positivo(s.get("perRun"));
                    Automacoes.Resultado r = automacoes.roda((String) a.get("id"), true, perRun == null ? 1 : perRun.intValue());
                    log.info("[agendador] {}: {}", a.get("name"), r.message());
                } catch (RuntimeException e) {
                    // Registra como RUN para respeitar o intervalo mesmo em erro (evita martelar a API).
                    try { automacoes.log((String) a.get("id"), "RUN", "ERROR", String.valueOf(e.getMessage())); } catch (RuntimeException ignorado) { }
                    log.error("[agendador] {}: {}", a.get("name"), e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.error("[agendador] falha no tick: {}", e.getMessage());
        } finally {
            rodando.set(false);
        }
    }

    private void listoes(Instant now) {
        for (Map<String, Object> sch : db.lista("SELECT * FROM \"CouponSchedule\" WHERE enabled AND \"everyMinutes\" > 0")) {
            if (!Agenda.naJanela(Agenda.minutosDoDia(now, Agenda.TZ), Texto.str(sch.get("startTime")), Texto.str(sch.get("endTime")))) continue;
            Instant last = (Instant) sch.get("lastSentAt");
            long every = ((Number) sch.get("everyMinutes")).longValue();
            if (last != null && now.toEpochMilli() - last.toEpochMilli() < every * 60_000 - 30_000) continue;
            String m = String.valueOf(sch.get("marketplace"));
            String canal = Texto.str(sch.get("telegramChannel"));
            if (!Texto.vazio(canal)) {
                try { importacao.importa((String) sch.get("userId"), m, canal); }
                catch (RuntimeException e) { log.error("[cupons] importar @{}: {}", canal, e.getMessage()); }
            }
            // Sem cupom válido e sem link não envia nada e não conta como disparo.
            if (cupons.usaveis((String) sch.get("userId"), m).isEmpty() && Texto.vazio(Texto.str(sch.get("link")))) continue;
            try {
                int n = cupons.enviaListao(sch, false);
                log.info("[cupons] listão {}: {} grupo(s)", Lojas.nome(m), n);
            } catch (RuntimeException e) {
                db.atualiza("CouponSchedule", (String) sch.get("id"), Map.of("lastSentAt", now)); // respeita o intervalo mesmo em erro
                log.error("[cupons] {}: {}", Lojas.nome(m), e.getMessage());
            }
        }
    }

    /** Backup automático todo dia entre 03:00 e 05:59 (SP); falhou, tenta de novo só depois de 1 h. Depois dele, a limpeza a cada 5 dias. */
    private void backupAutomatico() {
        int m = Agenda.minutosDoDia(Instant.now(), Agenda.TZ);
        if (m < 3 * 60 || m >= 6 * 60) return;
        if (System.currentTimeMillis() - backupFalhouEm < 3_600_000) return;
        if (!backupRodando.compareAndSet(false, true)) return;
        try {
            if (!backupPendente()) { limpezaAutomatica(); return; }
            Map<String, Object> b = backups.cria("auto");
            log.info("[backup] automático criado: {} (próximo amanhã)", b.get("file"));
        } catch (RuntimeException e) {
            backupFalhouEm = System.currentTimeMillis();
            log.error("[backup] automático falhou: {}", e.getMessage());
            try { db.insere("AutomationLog", Map.of("action", "BACKUP", "status", "ERROR", "message", String.valueOf(e.getMessage()), "createdAt", Instant.now())); } catch (RuntimeException ignorado) { }
        } finally {
            backupRodando.set(false);
        }
    }

    /** Já passou um dia (calendário de SP) desde o último backup automático? */
    private boolean backupPendente() {
        List<Map<String, Object>> autos = backups.lista().stream().filter(b -> "auto".equals(b.get("kind"))).toList();
        if (autos.isEmpty()) return true;
        String f = (String) autos.get(0).get("file");
        String lastDay = f.substring("ofertasdahora-".length(), "ofertasdahora-".length() + 8);
        String today = java.time.LocalDate.now(ZoneId.of(Agenda.TZ)).toString().replace("-", "");
        return !today.equals(lastDay) && today.compareTo(lastDay) > 0;
    }

    private void limpezaAutomatica() {
        try {
            if (!limpeza.naHora()) return;
            Map<String, Object> r = limpeza.executa();
            log.info("[limpeza] {} log(s), {} envio(s), {} conversa(s), {} arquivo(s) (próxima em {} dias)", r.get("logs"), r.get("jobs"), r.get("conversations"), r.get("files"), Limpeza.A_CADA_DIAS);
        } catch (RuntimeException e) {
            backupFalhouEm = System.currentTimeMillis();
            log.error("[limpeza] falhou: {}", e.getMessage());
            try { db.insere("AutomationLog", Map.of("action", "CLEANUP", "status", "ERROR", "message", String.valueOf(e.getMessage()), "createdAt", Instant.now())); } catch (RuntimeException ignorado) { }
        }
    }
}
