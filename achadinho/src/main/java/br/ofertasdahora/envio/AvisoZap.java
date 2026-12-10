package br.ofertasdahora.envio;

import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Avisos no WhatsApp do número cadastrado no Monitor de Envios (ALERT_WHATSAPP). Pedido do usuário em 2026-12-10:
 * "me manda notificação quando não conseguir enviar pelo Mercado Livre ou Shopee e troca de link" e "sempre, para
 * acompanhar, se deu erro no Telegram avisa".
 *
 * - Falha de envio (qualquer canal: WhatsApp, Telegram...): toda oferta que não saiu de vez vira uma linha; as
 *   linhas do mesmo minuto vão juntas numa mensagem só, para não chegar uma enxurrada.
 * - Troca de link e avisos do monitor: mensagem própria. Os de troca de link têm chave e não se repetem num prazo.
 * - Nada se perde se o WhatsApp estiver fora: fica na fila e tenta de novo a cada minuto por até 6 h (antes,
 *   o aviso do monitor era marcado como dado mesmo quando o envio falhava).
 * Roda numa linha própria: a conferência do número pode demorar e não pode segurar a fila de ofertas.
 */
@Service
public class AvisoZap {
    private static final Logger log = LoggerFactory.getLogger(AvisoZap.class);
    private static final Duration VALIDADE = Duration.ofHours(6);
    private static final int MAX_LINHAS = 12;
    private static final DateTimeFormatter HORA = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("America/Sao_Paulo"));

    private record Pendente(String texto, Instant criado) {}

    private final Db db;
    private final Configuracoes cfg;
    /** Provedor: o MonitorLojas também usa este serviço. */
    private final ObjectProvider<MonitorLojas> monitor;
    private final Deque<Pendente> fila = new ArrayDeque<>();
    private final List<String> falhas = new ArrayList<>();
    private int falhasDescartadas = 0;
    private final Map<String, Instant> ultimoPorChave = new ConcurrentHashMap<>();
    private final ScheduledExecutorService linha = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "aviso-zap"); t.setDaemon(true); return t; });

    public AvisoZap(Db db, Configuracoes cfg, ObjectProvider<MonitorLojas> monitor) {
        this.db = db; this.cfg = cfg; this.monitor = monitor;
        linha.scheduleWithFixedDelay(this::despacha, 60, 60, TimeUnit.SECONDS);
    }

    public boolean cadastrado() {
        try { String z = cfg.get("ALERT_WHATSAPP"); return z != null && !z.isBlank(); } catch (RuntimeException e) { return false; }
    }

    /** Mensagem pronta, sai sozinha na próxima passada (até 1 min). */
    public void mensagem(String texto) {
        if (!cadastrado()) return;
        synchronized (this) { fila.addLast(new Pendente(texto, Instant.now())); }
    }

    /** Mensagem que não se repete dentro do prazo (ex.: "links do Mercado Livre na reserva"). */
    public void unico(String chave, Duration prazo, String texto) {
        Instant agora = Instant.now(), antes = ultimoPorChave.get(chave);
        if (antes != null && antes.plus(prazo).isAfter(agora)) return;
        ultimoPorChave.put(chave, agora);
        mensagem(texto);
    }

    /** Libera a chave: o próximo aviso com ela sai mesmo dentro do prazo (ex.: o problema passou e voltou). */
    public void esquece(String chave) { ultimoPorChave.remove(chave); }

    /** Oferta que não saiu de vez. Junta com as outras do mesmo minuto. */
    public void falhaEnvio(String jobId, String erro) {
        if (!cadastrado()) return;
        String l;
        try {
            Map<String, Object> j = db.um("""
                    SELECT p.marketplace, p.title, c.name AS canal, c.type AS tipo
                    FROM "PromotionJob" j LEFT JOIN "Product" p ON p.id = j."productId" LEFT JOIN "Channel" c ON c.id = j."channelId"
                    WHERE j.id = :p0
                    """, jobId).orElse(Map.of());
            String loja = j.get("marketplace") == null ? "Oferta" : Lojas.nome(String.valueOf(j.get("marketplace")));
            String tipo = j.get("tipo") == null ? "" : Remetentes.nomeDoServico(String.valueOf(j.get("tipo")));
            String canal = Texto.str(j.get("canal"));
            l = "• " + HORA.format(Instant.now()) + " *" + loja + "* → " + tipo + (canal == null ? "" : " \"" + Texto.corta(canal, 40) + "\"")
                    + (j.get("title") == null ? "" : "\n   " + Texto.corta(String.valueOf(j.get("title")), 60))
                    + "\n   _" + Texto.corta(erro == null ? "erro sem detalhe" : erro, 180) + "_";
        } catch (RuntimeException e) {
            l = "• " + HORA.format(Instant.now()) + " envio " + jobId + ": " + Texto.corta(String.valueOf(erro), 180);
        }
        synchronized (this) {
            if (falhas.size() < MAX_LINHAS) falhas.add(l); else falhasDescartadas++;
        }
    }

    private void despacha() {
        try {
            synchronized (this) {
                if (!falhas.isEmpty()) {
                    int n = falhas.size() + falhasDescartadas;
                    StringBuilder sb = new StringBuilder("❌ *" + (n == 1 ? "Uma oferta não foi enviada" : n + " ofertas não foram enviadas") + "*\n\n");
                    sb.append(String.join("\n\n", falhas));
                    if (falhasDescartadas > 0) sb.append("\n\n…e mais ").append(falhasDescartadas).append(falhasDescartadas == 1 ? " falha." : " falhas.");
                    sb.append("\n\nO log completo está no Monitor de Envios da tela inicial. 😉");
                    fila.addLast(new Pendente(sb.toString(), Instant.now()));
                    falhas.clear();
                    falhasDescartadas = 0;
                }
            }
            while (true) {
                Pendente p;
                synchronized (this) { p = fila.peekFirst(); }
                if (p == null) return;
                if (p.criado().plus(VALIDADE).isBefore(Instant.now())) {
                    log.warn("[aviso] descartado depois de 6 h sem conseguir mandar: {}", Texto.corta(p.texto(), 80));
                    synchronized (this) { fila.pollFirst(); }
                    continue;
                }
                if (!cadastrado()) { synchronized (this) { fila.clear(); } return; }
                try {
                    monitor.getObject().enviaZap(p.texto(), dono());
                    synchronized (this) { fila.pollFirst(); }
                } catch (Exception e) {
                    // WhatsApp fora ou recusou: tenta de novo na próxima passada, na mesma ordem.
                    log.error("[aviso] WhatsApp não mandou o aviso (tenta de novo em 1 min): {}", e.getMessage());
                    return;
                }
            }
        } catch (RuntimeException e) {
            log.error("[aviso] falha: {}", e.getMessage());
        }
    }

    /** Quem cadastrou o número (para a correção do formato do número ficar no nome dele). */
    private String dono() {
        try {
            return db.um("SELECT \"updatedBy\" FROM \"AppSetting\" WHERE key = 'ALERT_WHATSAPP'").map(x -> Texto.str(x.get("updatedBy"))).orElse(null);
        } catch (RuntimeException e) { return null; }
    }
}
