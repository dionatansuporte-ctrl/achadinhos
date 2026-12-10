package br.ofertasdahora.envio;

import br.ofertasdahora.auth.Cripto;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.MercadoLivre;
import br.ofertasdahora.lojas.Shopee;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Fila de envios em cima do próprio Postgres (sem Redis): a tabela PromotionJob É a fila.
 * A cada 2 s pega os PENDING vencidos (FOR UPDATE SKIP LOCKED), marca PROCESSING e executa.
 * WhatsApp/Telegram fora do ar: espera voltar (até 6 h) sem gastar tentativa. Outro erro: 3 tentativas (30 s, 60 s...).
 */
@Service
public class Fila {
    private static final Logger log = LoggerFactory.getLogger(Fila.class);
    private static final int CONCORRENCIA = 5;
    private static final int MAX_TENTATIVAS = 3;
    private static final long OFFLINE_RETRY_MS = 60_000;
    private static final long OFFLINE_MAX_MS = 6 * 60 * 60_000L;

    private final Db db;
    private final Remetentes remetentes;
    private final Shopee shopee;
    private final MercadoLivre ml;
    private final ExecutorService pool = Executors.newFixedThreadPool(CONCORRENCIA, r -> { Thread t = new Thread(r, "fila"); t.setDaemon(true); return t; });
    private final Set<String> emAndamento = ConcurrentHashMap.newKeySet();
    private final Set<String> esperandoAvisado = ConcurrentHashMap.newKeySet();
    /** Envios que já saíram mas a marcação SENT falhou (o soltaPresos não pode devolver esses à fila). */
    private final Set<String> saiuSemMarcar = ConcurrentHashMap.newKeySet();
    private volatile boolean iniciada = false;

    /** Aviso no WhatsApp de cada oferta que não saiu (pedido do usuário em 2026-12-10). */
    private final AvisoZap aviso;

    public Fila(Db db, Remetentes remetentes, Shopee shopee, MercadoLivre ml, AvisoZap aviso) {
        this.db = db; this.remetentes = remetentes; this.shopee = shopee; this.ml = ml; this.aviso = aviso;
    }

    /** Pega até `limite` jobs prontos e marca PROCESSING. Datas estão em UTC numa coluna sem fuso: comparar com now() AT TIME ZONE 'utc'. */
    private List<String> reserva(int limite) {
        if (limite <= 0) return List.of();
        return db.lista("""
                UPDATE "PromotionJob" SET status = 'PROCESSING' WHERE id IN (
                  SELECT id FROM "PromotionJob" WHERE status = 'PENDING' AND "scheduledAt" <= (now() AT TIME ZONE 'utc')
                  ORDER BY "scheduledAt" LIMIT :p0 FOR UPDATE SKIP LOCKED
                ) RETURNING id""", limite).stream().map(r -> (String) r.get("id")).toList();
    }

    /**
     * tick e soltaPresos usam a mesma trava (synchronized): com o agendador em várias threads, soltaPresos podia
     * devolver à fila um envio que o tick acabou de reservar e ainda não tinha posto em emAndamento → envio em dobro.
     */
    @Scheduled(fixedDelay = 2000, initialDelay = 5000)
    public synchronized void tick() {
        try {
            if (!iniciada) {
                iniciada = true;
                int n = db.executa("UPDATE \"PromotionJob\" SET status = 'PENDING' WHERE status = 'PROCESSING'");
                if (n > 0) log.info("Fila: {} envio(s) que ficaram presos voltaram para a fila.", n);
            }
            int livres = CONCORRENCIA - emAndamento.size();
            for (String id : reserva(livres)) {
                emAndamento.add(id);
                pool.submit(() -> { try { roda(id); } finally { emAndamento.remove(id); } });
            }
        } catch (RuntimeException e) {
            log.error("Fila: erro ao buscar envios: {}", e.getMessage());
        }
        ultimoTick = System.currentTimeMillis();
    }

    /** A cada 2 min: devolve à fila o envio que ficou preso em PROCESSING sem estar rodando. */
    @Scheduled(fixedDelay = 120_000, initialDelay = 120_000)
    public synchronized void soltaPresos() {
        try {
            // Envios que SAÍRAM mas não deu para marcar SENT (banco oscilou): tenta marcar de novo e nunca devolve à fila.
            for (String id : new ArrayList<>(saiuSemMarcar)) {
                try { db.executa("UPDATE \"PromotionJob\" SET status = 'SENT', \"sentAt\" = :p1, \"errorMessage\" = null WHERE id = :p0", id, Instant.now()); saiuSemMarcar.remove(id); }
                catch (RuntimeException ignorado) { }
            }
            List<String> rodando = new ArrayList<>(emAndamento);
            rodando.addAll(saiuSemMarcar);
            int n = rodando.isEmpty() ? db.executa("UPDATE \"PromotionJob\" SET status = 'PENDING' WHERE status = 'PROCESSING'")
                    : db.executa("UPDATE \"PromotionJob\" SET status = 'PENDING' WHERE status = 'PROCESSING' AND id NOT IN (:p0)", rodando);
            if (n > 0) log.info("Fila: {} envio(s) presos voltaram para a fila.", n);
        } catch (RuntimeException ignorado) { /* banco fora: tenta na próxima */ }
    }

    /** Renova os tokens do Mercado Livre que estão para vencer (a cada 5 min). */
    @Scheduled(fixedDelay = 300_000, initialDelay = 15_000)
    public void renovaTokensMl() {
        try {
            if (ml.soSessao()) return; // Mercado Livre só pela sessão de afiliado: o token do app não é mais usado

            for (Map<String, Object> a : db.lista("SELECT * FROM \"AffiliateAccount\" WHERE marketplace = 'MERCADO_LIVRE' AND \"refreshToken\" IS NOT NULL")) {
                Instant exp = (Instant) a.get("expiresAt");
                if (exp != null && exp.isAfter(Instant.now().plusSeconds(300))) continue;
                try { ml.salvaTokens((String) a.get("userId"), ml.renovaToken(Cripto.decifra((String) a.get("refreshToken")))); }
                catch (RuntimeException e) { log.error("Falha ao renovar token do Mercado Livre ({}): {}", a.get("id"), e.getMessage()); }
            }
        } catch (RuntimeException ignorado) { }
    }

    // ---------- reinício automático (pedido do usuário em 2026-11-17) ----------
    // 40 min tentando enviar sem nenhum envio dar certo, ou 40 min com a fila travada: o Java se encerra e o
    // OfertasDaHora.exe religa tudo em 10 s (os envios presos voltam para a fila e os que esperavam saem).
    private static final long REINICIO_MS = 40 * 60_000L;
    private static final long FALHA_RECENTE_MS = 10 * 60_000L;
    private final Map<String, Long> inicioDoEnvio = new ConcurrentHashMap<>();
    private volatile long semSucessoDesde = 0;   // primeira tentativa sem sucesso depois do último envio que saiu
    private volatile long ultimaFalha = 0;
    private volatile long ultimoTick = System.currentTimeMillis();
    private volatile boolean reiniciando = false;

    private void deuCerto() { semSucessoDesde = 0; }

    private void naoSaiu() {
        long agora = System.currentTimeMillis();
        if (semSucessoDesde == 0) semSucessoDesde = agora;
        ultimaFalha = agora;
    }

    /** Não é synchronized de propósito: precisa rodar mesmo com o tick travado. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 120_000)
    public void vigiaReinicio() {
        if (reiniciando) return;
        long agora = System.currentTimeMillis();
        String motivo = null;
        long desde = semSucessoDesde;
        if (desde != 0 && agora - desde > REINICIO_MS && agora - ultimaFalha < FALHA_RECENTE_MS)
            motivo = "há mais de 40 min tentando enviar e nenhuma oferta saiu";
        else if (agora - ultimoTick > REINICIO_MS)
            motivo = "a fila de envios está travada há mais de 40 min";
        else for (Map.Entry<String, Long> e : inicioDoEnvio.entrySet())
            if (agora - e.getValue() > REINICIO_MS) { motivo = "o envio " + e.getKey() + " está travado há mais de 40 min"; break; }
        if (motivo == null) return;
        reiniciando = true;
        log.error("Reinício automático: {}. O sistema vai religar sozinho e reenviar o que está na fila.", motivo);
        // Se o desligamento normal travar também, corta à força depois de 20 s.
        Thread forca = new Thread(() -> { try { Thread.sleep(20_000); } catch (InterruptedException ignorado) { } Runtime.getRuntime().halt(3); }, "reinicio-forcado");
        forca.setDaemon(true);
        forca.start();
        new Thread(() -> System.exit(3), "reinicio").start();
    }

    private void roda(String jobId) {
        inicioDoEnvio.put(jobId, System.currentTimeMillis());
        try { roda2(jobId); } finally { inicioDoEnvio.remove(jobId); }
    }

    private void roda2(String jobId) {
        try {
            executa(jobId);
            if (esperandoAvisado.remove(jobId)) log.info("Envio {} saiu depois que o serviço voltou.", jobId);
        } catch (Exception e) {
            naoSaiu();
            try { db.executa("UPDATE \"PromotionJob\" SET status = 'FAILED', \"errorMessage\" = :p1 WHERE id = :p0 AND status = 'PROCESSING'", jobId, Texto.corta(String.valueOf(e.getMessage()), 500)); } catch (RuntimeException ignorado) { }
            String r;
            try { r = novaTentativa(jobId, e); } catch (RuntimeException x) { r = "failed"; }
            if ("waiting".equals(r)) {
                if (esperandoAvisado.add(jobId)) log.info("Envio {} esperando o serviço reconectar (tenta de novo a cada minuto).", jobId);
                return;
            }
            esperandoAvisado.remove(jobId);
            log.error("Envio {} falhou{}: {}", jobId, "retry".equals(r) ? ", vai tentar de novo" : "", e.getMessage());
            // Não saiu de vez (sem nova tentativa): avisa no WhatsApp com o motivo gravado no envio.
            if (!"retry".equals(r)) {
                String motivo = null;
                try { motivo = db.um("SELECT \"errorMessage\" FROM \"PromotionJob\" WHERE id = :p0", jobId).map(x -> Texto.str(x.get("errorMessage"))).orElse(null); } catch (RuntimeException ignorado) { }
                aviso.falhaEnvio(jobId, motivo != null ? motivo : e.getMessage());
            }
        }
    }

    private String novaTentativa(String jobId, Exception e) {
        Map<String, Object> job = db.um("SELECT j.attempts, j.status, j.\"createdAt\", j.\"automationId\", c.type FROM \"PromotionJob\" j JOIN \"Channel\" c ON c.id = j.\"channelId\" WHERE j.id = :p0", jobId).orElse(null);
        if (job == null || !"FAILED".equals(job.get("status"))) return "failed";
        String tipo = String.valueOf(job.get("type"));
        int attempts = ((Number) job.get("attempts")).intValue();
        if (e instanceof Remetente.Desconectado) {
            Instant criado = (Instant) job.get("createdAt");
            if (Instant.now().toEpochMilli() - criado.toEpochMilli() < OFFLINE_MAX_MS) {
                String msg = "TELEGRAM".equals(tipo) ? "Telegram sem resposta; tenta de novo em 1 minuto." : "Esperando o WhatsApp reconectar.";
                db.executa("UPDATE \"PromotionJob\" SET status = 'PENDING', attempts = :p1, \"errorMessage\" = :p2, \"scheduledAt\" = :p3 WHERE id = :p0", jobId, Math.max(0, attempts - 1), msg, Instant.now().plusMillis(OFFLINE_RETRY_MS));
                return "waiting";
            }
            String msg = "O " + Remetentes.nomeDoServico(tipo) + " ficou " + ("TELEGRAM".equals(tipo) ? "sem responder" : "desconectado") + " por mais de " + (OFFLINE_MAX_MS / 3_600_000) + " horas; a oferta não foi enviada.";
            db.executa("UPDATE \"PromotionJob\" SET \"errorMessage\" = :p1 WHERE id = :p0", jobId, msg);
            db.insere("AutomationLog", Map.of("automationId", job.get("automationId"), "channel", tipo, "action", "SEND", "status", "ERROR", "message", msg, "createdAt", Instant.now()));
            return "gave-up";
        }
        if (attempts >= MAX_TENTATIVAS) return "failed";
        db.executa("UPDATE \"PromotionJob\" SET status = 'PENDING', \"scheduledAt\" = :p1 WHERE id = :p0", jobId, Instant.now().plusMillis(30_000L * Math.max(1, attempts)));
        return "retry";
    }

    /** Executa um envio: link rastreado da Shopee, entrega pelo remetente do canal, marca SENT. */
    public void executa(String jobId) throws Exception {
        Map<String, Object> job = db.um("SELECT * FROM \"PromotionJob\" WHERE id = :p0", jobId).orElseThrow(() -> new IllegalStateException("Job não encontrado."));
        if ("SENT".equals(job.get("status"))) return; // já saiu numa tentativa cuja resposta se perdeu
        Map<String, Object> canal = db.um("SELECT * FROM \"Channel\" WHERE id = :p0", job.get("channelId")).orElseThrow(() -> new IllegalStateException("Canal não encontrado."));
        if (!Boolean.TRUE.equals(canal.get("enabled"))) {
            db.executa("UPDATE \"PromotionJob\" SET status = 'FAILED', \"errorMessage\" = 'Envio parado: o canal está pausado.' WHERE id = :p0", jobId);
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>(Texto.mapa(job.get("payloadJson")));
        db.executa("UPDATE \"PromotionJob\" SET status = 'PROCESSING', attempts = attempts + 1 WHERE id = :p0", jobId);
        String tipo = String.valueOf(canal.get("type"));
        Map<String, Object> produto = job.get("productId") == null ? Map.of() : db.um("SELECT marketplace, \"productUrl\" FROM \"Product\" WHERE id = :p0", job.get("productId")).orElse(Map.of());
        // Shopee: o link sai marcado com o grupo (subId "g<canal>") para a tela de Vendas mostrar de onde veio cada pedido.
        String affiliateUrl = Texto.str(payload.get("affiliateUrl")), text = Texto.str(payload.get("text"));
        if ("SHOPEE".equals(produto.get("marketplace")) && !"INSTAGRAM".equals(tipo) && !Texto.vazio(affiliateUrl) && text != null && text.contains(affiliateUrl)) {
            String tracked = Texto.str(payload.get("trackedUrl"));
            if (tracked == null) tracked = shopee.linkRastreado((String) produto.get("productUrl"), "g" + canal.get("id"));
            if (tracked != null) {
                payload.put("text", text.replace(affiliateUrl, tracked));
                Map<String, Object> card = Texto.mapa(payload.get("card"));
                if (!card.isEmpty() && affiliateUrl.equals(card.get("url"))) { Map<String, Object> c2 = new LinkedHashMap<>(card); c2.put("url", tracked); payload.put("card", c2); }
                if (payload.get("trackedUrl") == null) {
                    Map<String, Object> salvo = new LinkedHashMap<>(Texto.mapa(job.get("payloadJson")));
                    salvo.put("trackedUrl", tracked);
                    try { db.atualiza("PromotionJob", jobId, Map.of("payloadJson", salvo)); } catch (RuntimeException ignorado) { }
                }
                payload.put("trackedUrl", tracked);
            }
        }
        Map<String, Object> extra;
        try {
            Remetente r = remetentes.para(tipo);
            if (r == null) throw new Remetente.Desconectado(Remetentes.nomeDoServico(tipo) + " não está conectado.");
            extra = r.envia(canal, payload, jobId);
        } catch (Remetente.Incerto e) {
            // Pode ter saído (o serviço demorou a confirmar). Não tenta de novo: oferta repetida no grupo é pior que uma a menos.
            try { db.executa("UPDATE \"PromotionJob\" SET status = 'FAILED', \"errorMessage\" = :p1 WHERE id = :p0", jobId, Texto.corta(e.getMessage(), 500)); } catch (RuntimeException ignorado) { }
            log.warn("[envio] {} sem confirmação: {}", jobId, e.getMessage());
            aviso.falhaEnvio(jobId, e.getMessage());
            naoSaiu();
            return;
        } catch (Exception e) {
            try { db.executa("UPDATE \"PromotionJob\" SET status = 'FAILED', \"errorMessage\" = :p1 WHERE id = :p0", jobId, Texto.corta(String.valueOf(e.getMessage()), 500)); } catch (RuntimeException ignorado) { }
            // Serviço fora do ar: a fila espera ele voltar; não enche o Histórico com um erro por minuto.
            if (!(e instanceof Remetente.Desconectado)) {
                try { db.insere("AutomationLog", Map.of("automationId", job.get("automationId"), "channel", tipo, "action", "SEND", "status", "ERROR", "message", String.valueOf(e.getMessage()), "createdAt", Instant.now())); } catch (RuntimeException ignorado) { }
            }
            throw e;
        }
        // Já saiu: daqui em diante um erro do banco NÃO pode virar FAILED, senão manda em dobro.
        deuCerto();
        try {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("status", "SENT"); d.put("sentAt", Instant.now()); d.put("errorMessage", null);
            if (extra != null && !extra.isEmpty()) {
                Map<String, Object> salvo = new LinkedHashMap<>(Texto.mapa(job.get("payloadJson")));
                if (payload.get("trackedUrl") != null) salvo.put("trackedUrl", payload.get("trackedUrl"));
                salvo.putAll(extra);
                d.put("payloadJson", salvo);
            }
            boolean marcado = false;
            for (int t = 0; t < 3 && !marcado; t++) {
                try { db.atualiza("PromotionJob", jobId, d); marcado = true; }
                catch (RuntimeException e) { if (t == 2) throw e; try { Thread.sleep(1000); } catch (InterruptedException x) { Thread.currentThread().interrupt(); } }
            }
        } catch (RuntimeException e) {
            saiuSemMarcar.add(jobId); // o soltaPresos tenta marcar depois e não devolve à fila
            log.error("[envio] {} saiu, mas não consegui marcar SENT (tento de novo depois): {}", jobId, e.getMessage());
        }
        try { db.insere("AutomationLog", Map.of("automationId", job.get("automationId"), "channel", tipo, "action", "SEND", "status", "OK", "message", "Envio realizado: " + canal.get("name"), "createdAt", Instant.now())); } catch (RuntimeException ignorado) { }
    }
}
