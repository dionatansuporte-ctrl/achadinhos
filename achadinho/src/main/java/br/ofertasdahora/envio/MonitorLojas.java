package br.ofertasdahora.envio;

import br.ofertasdahora.config.Email;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Busca;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.ofertas.Agenda;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Monitor de envios por loja (pedido do usuário em 2026-12-09): para cada loja usada por uma automação ativa
 * (Mercado Livre, Shopee, Amazon), diz se as ofertas dela estão saindo. Fica vermelho quando a loja está sem
 * envio há mais tempo que o esperado dentro do horário das automações, ou quando só dá falha; amarelo quando
 * há falha ou busca com erro mas algo ainda sai. A cada 5 min, quem ficou vermelho vira aviso no Histórico e
 * e-mail (se o SMTP estiver configurado); quando volta ao normal, avisa também. O estado fica no próprio
 * Histórico (action MONITOR), então reiniciar o sistema não repete o e-mail.
 */
@Service
public class MonitorLojas {
    private static final Logger log = LoggerFactory.getLogger(MonitorLojas.class);
    /** Sem envio por menos que isto nunca é problema (rodadas a cada 30 min, fila, reinício de 40 min...). */
    private static final long MIN_SILENCIO_MIN = 90;
    private static final long FILA_PARADA_MIN = 30;

    private final Db db;
    private final Email email;
    private final br.ofertasdahora.config.Configuracoes cfg;
    /** Provedor (não o WhatsApp direto) para não criar dependência circular entre os serviços na partida. */
    private final org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.whatsapp.WhatsApp> whatsApp;

    /** Fila dos avisos no WhatsApp: se o WhatsApp estiver fora, tenta de novo em vez de perder o aviso. */
    private final AvisoZap aviso;

    public MonitorLojas(Db db, Email email, br.ofertasdahora.config.Configuracoes cfg, org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.whatsapp.WhatsApp> whatsApp, AvisoZap aviso) {
        this.db = db; this.email = email; this.cfg = cfg; this.whatsApp = whatsApp; this.aviso = aviso;
    }

    /** Uma automação ativa com agenda, e as lojas que ela usa. */
    private record Auto(String id, Set<String> lojas, long every, Long minDesdeAbertura, Instant updatedAt) {}

    /** Situação das lojas do usuário: só as que têm automação ativa ou tiveram envio nos últimos 7 dias. */
    public List<Map<String, Object>> situacao(String userId) {
        Instant agora = Instant.now();
        List<Auto> autos = automacoes(userId, agora);
        Instant h24 = agora.minus(Duration.ofHours(24)), h2 = agora.minus(Duration.ofHours(2)), d7 = agora.minus(Duration.ofDays(7));
        // "Zerar" (pedido do usuário em 2026-12-09): falhas e erros só contam a partir do clique.
        Instant zerado = zeradoEm(userId);
        Instant f24 = maior(h24, zerado), f2 = maior(h2, zerado);

        Map<String, Map<String, Object>> por = new HashMap<>();
        for (Map<String, Object> l : db.lista("""
                SELECT p.marketplace AS loja,
                       max(j."sentAt") FILTER (WHERE j.status = 'SENT') AS ultimo,
                       count(*) FILTER (WHERE j.status = 'SENT' AND j."sentAt" >= :p1) AS env24,
                       count(*) FILTER (WHERE j.status = 'FAILED' AND j."createdAt" >= :p4) AS fal24,
                       count(*) FILTER (WHERE j.status = 'SENT' AND j."sentAt" >= :p2) AS env2,
                       count(*) FILTER (WHERE j.status = 'FAILED' AND j."createdAt" >= :p5) AS fal2,
                       count(*) FILTER (WHERE j.status = 'PENDING') AS fila,
                       min(j."scheduledAt") FILTER (WHERE j.status = 'PENDING') AS fila_desde
                FROM "PromotionJob" j JOIN "Automation" a ON a.id = j."automationId" JOIN "Product" p ON p.id = j."productId"
                WHERE a."userId" = :p0 AND j."createdAt" >= :p3
                GROUP BY p.marketplace
                """, userId, h24, h2, d7, f24, f2)) por.put(String.valueOf(l.get("loja")), l);

        List<Map<String, Object>> out = new ArrayList<>();
        for (String loja : Lojas.LISTA) {
            List<Auto> daLoja = autos.stream().filter(a -> a.lojas().contains(loja)).toList();
            Map<String, Object> e = por.getOrDefault(loja, Map.of());
            if (daLoja.isEmpty() && e.isEmpty()) continue;
            out.add(avalia(userId, loja, daLoja, e, agora, zerado));
        }
        return out;
    }

    private Map<String, Object> avalia(String userId, String loja, List<Auto> daLoja, Map<String, Object> e, Instant agora, Instant zerado) {
        Instant desde = maior(agora.minus(Duration.ofHours(24)), zerado);
        String nome = Lojas.nome(loja);
        Instant ultimo = (Instant) e.get("ultimo");
        long env24 = n(e.get("env24")), fal24 = n(e.get("fal24")), env2 = n(e.get("env2")), fal2 = n(e.get("fal2")), fila = n(e.get("fila"));
        Instant filaDesde = (Instant) e.get("fila_desde");

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("marketplace", loja);
        r.put("name", nome);
        r.put("lastSentAt", ultimo);
        r.put("sent24h", env24);
        r.put("failed24h", fal24);
        r.put("pending", fila);
        r.put("automations", daLoja.size());

        List<Auto> naJanela = daLoja.stream().filter(a -> a.minDesdeAbertura() != null).toList();
        String status, titulo;
        List<String> detalhes = new ArrayList<>();
        if (daLoja.isEmpty()) {
            status = "idle"; titulo = "Nenhuma automação ativa usa " + nome + ".";
        } else if (naJanela.isEmpty()) {
            status = "sleep"; titulo = "Fora do horário das automações.";
        } else {
            // Silêncio esperado: 3 rodadas da automação mais frequente, nunca menos de 90 min. Conta a partir do
            // último envio, da abertura do horário de hoje, ou da última mudança na automação.
            long every = naJanela.stream().mapToLong(Auto::every).min().orElse(30);
            long limite = Math.max(MIN_SILENCIO_MIN, every * 3);
            // O início do sistema NÃO conta: o reinício automático de 40 min esconderia justamente a loja parada.
            Instant ref = ultimo != null ? ultimo : Instant.EPOCH;
            // Antes de a primeira automação da loja abrir o horário (ou ser mudada), não havia o que esperar.
            Instant maisCedo = naJanela.stream().map(a -> {
                Instant abriu = agora.minus(Duration.ofMinutes(a.minDesdeAbertura()));
                return a.updatedAt() != null && a.updatedAt().isAfter(abriu) ? a.updatedAt() : abriu;
            }).min(Comparator.naturalOrder()).orElse(Instant.EPOCH);
            if (maisCedo.isAfter(ref)) ref = maisCedo;
            ref = maior(ref, zerado);
            long silencio = Duration.between(ref, agora).toMinutes();
            if (silencio > limite) {
                status = "error";
                titulo = ultimo == null ? "Nenhuma oferta " + Lojas.da(loja) + " enviada ainda." : "Sem enviar ofertas " + Lojas.da(loja) + " há " + tempo(Duration.between(ultimo, agora).toMinutes()) + ".";
            } else if (fal2 >= 3 && env2 == 0) {
                status = "error"; titulo = "Os envios " + Lojas.da(loja) + " estão falhando.";
            } else {
                status = "ok"; titulo = "Enviando normalmente.";
            }
        }

        if (fal24 > 0) {
            db.um("""
                    SELECT j."errorMessage" FROM "PromotionJob" j JOIN "Automation" a ON a.id = j."automationId" JOIN "Product" p ON p.id = j."productId"
                    WHERE a."userId" = :p0 AND p.marketplace = :p1 AND j.status = 'FAILED' AND j."errorMessage" IS NOT NULL AND j."createdAt" >= :p2 ORDER BY j."createdAt" DESC LIMIT 1
                    """, userId, loja, desde).map(x -> Texto.str(x.get("errorMessage"))).ifPresent(m -> detalhes.add(fal24 + (fal24 == 1 ? " falha" : " falhas") + (zerado != null && zerado.equals(desde) ? " desde que você zerou" : " em 24 h") + ". Última: " + Texto.corta(m, 160)));
        }
        if (!daLoja.isEmpty()) {
            // Erro de busca nas últimas 3 h (ex.: "Mercado Livre: sessão expirada") ou loja coberta pela Shopee.
            List<String> ids = daLoja.stream().map(Auto::id).toList();
            db.um("""
                    SELECT status, message, "createdAt" FROM "AutomationLog" WHERE "automationId" IN (:p0) AND action IN ('SEARCH','RUN')
                    AND "createdAt" >= :p1 AND (status = 'ERROR' OR message LIKE '%sem busca%') AND message LIKE :p2 ORDER BY "createdAt" DESC LIMIT 1
                    """, ids, maior(agora.minus(Duration.ofHours(3)), zerado), "%" + nome + "%").ifPresent(x -> {
                String m = Texto.str(x.get("message"));
                detalhes.add(m != null && m.contains("sem busca") ? "A busca " + Lojas.da(loja) + " não está funcionando: a Shopee está cobrindo." : "Erro na busca: " + Texto.corta(m, 160));
            });
        }
        if (fila > 0 && filaDesde != null && Duration.between(filaDesde, agora).toMinutes() > FILA_PARADA_MIN)
            detalhes.add(fila + (fila == 1 ? " envio parado" : " envios parados") + " na fila há " + tempo(Duration.between(filaDesde, agora).toMinutes()) + ".");
        if ("ok".equals(status) && !detalhes.isEmpty()) { status = "warn"; titulo = "Enviando, mas com problemas."; }
        // Parada sem erro nenhum (pedido do usuário em 2026-12-09: "mostre o log para identificar o problema"):
        // diz o que a busca da loja trouxe nas últimas 2 h, que é onde a causa costuma estar.
        if ("error".equals(status) && !daLoja.isEmpty()) detalhes.add(0, motivoBusca(userId, loja, agora));

        r.put("status", status);
        r.put("title", titulo);
        r.put("details", detalhes);
        r.put("errors", "ok".equals(status) || "idle".equals(status) ? List.of() : erros(userId, loja, daLoja, desde, agora));
        return r;
    }

    /** O que a busca da loja trouxe nas últimas 2 h (produtos que ela atualizou) e quantos ainda não tinham saído. */
    private String motivoBusca(String userId, String loja, Instant agora) {
        Instant h2 = agora.minus(Duration.ofHours(2)), d5 = agora.minus(Duration.ofDays(5));
        Map<String, Object> x = db.um("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM "PromotionJob" j WHERE j."productId" = p.id AND j.status = 'SENT')) AS nunca,
                       count(*) FILTER (WHERE EXISTS (SELECT 1 FROM "PromotionJob" j WHERE j."productId" = p.id AND j.status = 'SENT' AND j."sentAt" >= :p3)) AS recentes
                FROM "Product" p JOIN "AffiliateAccount" c ON c.id = p."accountId"
                WHERE c."userId" = :p0 AND p.marketplace = :p1 AND p."updatedAt" >= :p2
                """, userId, loja, h2, d5).orElse(Map.of());
        long total = n(x.get("total")), nunca = n(x.get("nunca")), recentes = n(x.get("recentes"));
        String da = Lojas.da(loja);
        if (total == 0) return "Motivo provável: a busca " + da + " não trouxe nenhum produto nas últimas 2 h (veja no log abaixo se ela rodou).";
        String base = "Nas últimas 2 h a busca " + da + " trouxe " + total + (total == 1 ? " produto" : " produtos");
        if (nunca == 0) return base + ", mas todos já tinham sido enviados antes (" + recentes + " nos últimos 5 dias). Sem produto novo, as automações escolhem as outras lojas. Para destravar: troque/adicione termos de busca ou ligue a repetição.";
        return base + ", " + nunca + (nunca == 1 ? " nunca enviado" : " nunca enviados") + ", mas nenhum foi escolhido: ficaram fora do filtro (preço, desconto, vendidos) ou perderam para ofertas melhores de outras lojas.";
    }

    /**
     * Registro dos erros da loja nas últimas 24 h (pedido do usuário: "se tiver erro me mostre o log"): falhas de
     * envio (com o grupo) e erros de busca/rodada das automações dela, do mais novo ao mais velho.
     */
    private List<Map<String, Object>> erros(String userId, String loja, List<Auto> daLoja, Instant d1, Instant agora) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> x : db.lista("""
                SELECT j."createdAt" AS quando, j."errorMessage" AS msg, c.name AS canal, a.name AS automacao
                FROM "PromotionJob" j JOIN "Automation" a ON a.id = j."automationId" JOIN "Product" p ON p.id = j."productId" JOIN "Channel" c ON c.id = j."channelId"
                WHERE a."userId" = :p0 AND p.marketplace = :p1 AND j."errorMessage" IS NOT NULL AND j."createdAt" >= :p2
                ORDER BY j."createdAt" DESC LIMIT 15
                """, userId, loja, d1))
            out.add(linha(x.get("quando"), "Falha no envio", "error", x.get("automacao"), x.get("canal"), x.get("msg")));
        if (!daLoja.isEmpty()) {
            List<String> ids = daLoja.stream().map(Auto::id).toList();
            for (Map<String, Object> x : db.lista("""
                    SELECT l."createdAt" AS quando, l.action, l.message AS msg, a.name AS automacao FROM "AutomationLog" l JOIN "Automation" a ON a.id = l."automationId"
                    WHERE l."automationId" IN (:p0) AND l.status = 'ERROR' AND l."createdAt" >= :p1
                    AND l.action IN ('SEARCH', 'RUN', 'GENERATE_JOBS') AND l.message LIKE :p2 ORDER BY l."createdAt" DESC LIMIT 15
                    """, ids, d1, "%" + Lojas.nome(loja) + "%"))
                out.add(linha(x.get("quando"), "SEARCH".equals(x.get("action")) ? "Erro na busca" : "Erro na rodada", "error", x.get("automacao"), null, x.get("msg")));
            // Atividade das últimas 3 h (buscas e rodadas que deram certo): mostra o que a automação achou e por que
            // pulou produtos, para entender uma parada que não gerou erro nenhum.
            for (Map<String, Object> x : db.lista("""
                    SELECT l."createdAt" AS quando, l.action, l.message AS msg, a.name AS automacao FROM "AutomationLog" l JOIN "Automation" a ON a.id = l."automationId"
                    WHERE l."automationId" IN (:p0) AND l.status <> 'ERROR' AND l."createdAt" >= :p1
                    AND l.action IN ('SEARCH', 'RUN') ORDER BY l."createdAt" DESC LIMIT 30
                    """, ids, maior(agora.minus(Duration.ofHours(3)), d1)))
                out.add(linha(x.get("quando"), "SEARCH".equals(x.get("action")) ? "Busca" : "Rodada", "info", x.get("automacao"), null, x.get("msg")));
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> (Instant) m.get("at")).reversed());
        return out.size() > 40 ? new ArrayList<>(out.subList(0, 40)) : out;
    }

    private static Map<String, Object> linha(Object quando, String tipo, String nivel, Object automacao, Object canal, Object msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", quando); m.put("kind", tipo); m.put("level", nivel); m.put("automation", automacao); m.put("channel", canal); m.put("message", Texto.corta(String.valueOf(msg), 500));
        return m;
    }

    /** Automações ativas e agendadas do usuário, com as lojas de cada uma e há quanto tempo o horário dela abriu. */
    private List<Auto> automacoes(String userId, Instant agora) {
        List<Auto> out = new ArrayList<>();
        for (Map<String, Object> a : db.lista("SELECT id, \"rulesJson\", \"scheduleJson\", \"listId\", timezone, \"updatedAt\" FROM \"Automation\" WHERE \"userId\" = :p0 AND status = 'ACTIVE'", userId)) {
            Map<String, Object> s = Texto.mapa(a.get("scheduleJson"));
            Double every = Texto.positivo(s.get("everyMinutes"));
            if (every == null) continue;
            Map<String, Object> rules = Texto.mapa(a.get("rulesJson"));
            Set<String> lojas = new LinkedHashSet<>();
            if (Busca.temBusca(rules)) lojas.addAll(Busca.lojas(Texto.mapa(rules.get("shopeeSearch"))));
            else if (Lojas.valida(rules.get("marketplace"))) lojas.add(String.valueOf(rules.get("marketplace")));
            else if (a.get("listId") != null)
                for (Map<String, Object> l : db.lista("SELECT DISTINCT p.marketplace FROM \"ListProduct\" lp JOIN \"Product\" p ON p.id = lp.\"productId\" WHERE lp.\"listId\" = :p0 AND p.active", a.get("listId")))
                    lojas.add(String.valueOf(l.get("marketplace")));
            if (lojas.isEmpty()) continue;
            int agoraMin = Agenda.minutosDoDia(agora, Texto.str(a.get("timezone")));
            Integer aberto = Agenda.minutosDesdeAbertura(agoraMin, Texto.str(s.get("startTime")), Texto.str(s.get("endTime")));
            Instant upd = a.get("updatedAt") instanceof Instant i ? i : null;
            out.add(new Auto((String) a.get("id"), lojas, every.longValue(), aberto == null ? null : aberto.longValue(), upd));
        }
        return out;
    }

    /** A cada 5 min: avisa (Histórico + e-mail) quando uma loja fica vermelha e quando volta. */
    @Scheduled(fixedDelay = 5 * 60_000L, initialDelay = 10 * 60_000L)
    public void vigia() {
        try {
            for (Map<String, Object> u : db.lista("SELECT DISTINCT u.id, u.email, u.name FROM \"User\" u JOIN \"Automation\" a ON a.\"userId\" = u.id WHERE a.status = 'ACTIVE' AND u.status = 'ACTIVE'")) {
                String userId = (String) u.get("id");
                try { vigiaUsuario(userId, Texto.str(u.get("email")), Texto.str(u.get("name"))); }
                catch (RuntimeException e) { log.error("[monitor] {}: {}", userId, e.getMessage()); }
            }
        } catch (RuntimeException e) {
            log.error("[monitor] falha: {}", e.getMessage());
        }
    }

    /**
     * Manda uma mensagem ao número dos avisos (ALERT_WHATSAPP) e devolve o número usado. Confere antes o formato certo
     * (com ou sem o nono dígito): o WhatsApp recusa em silêncio o formato errado (2026-12-09: salvo com o 9, conta
     * registrada sem ele, nenhum aviso chegou). Se achar outro formato, salva o novo. Usado pelo vigia e pelo botão "Testar".
     */
    public String enviaZap(String texto, String userId) throws Exception {
        String zap = cfg.get("ALERT_WHATSAPP");
        if (zap == null || zap.isBlank()) throw new IllegalStateException("Nenhum número cadastrado para os avisos.");
        String num = zap.replaceAll("@.*", "");
        try {
            String real = whatsApp.getObject().resolveTelefone(num, null);
            if (real != null && !real.replaceAll("@.*", "").equals(num)) {
                log.warn("[monitor] número dos avisos corrigido de {} para {}", num, real.replaceAll("@.*", ""));
                num = real.replaceAll("@.*", "");
                cfg.salva(Map.of("ALERT_WHATSAPP", num), userId);
            }
        } catch (br.ofertasdahora.whatsapp.WaSessao.NaoConectado e) { throw e; }
        catch (Exception e) {
            // Conferência não respondeu: usa o formato mais provável (DDD 31+ sem o 9) e salva.
            String provavel = br.ofertasdahora.whatsapp.WhatsApp.formatoProvavelBr(num);
            log.warn("[monitor] não conferiu o número dos avisos ({}); usando {}", e.getMessage(), provavel);
            if (!provavel.equals(num)) { num = provavel; cfg.salva(Map.of("ALERT_WHATSAPP", num), userId); }
        }
        whatsApp.getObject().enviaTexto(num + "@s.whatsapp.net", texto, null, null);
        return num;
    }

    private void vigiaUsuario(String userId, String para, String nomeUsuario) {
        List<String> ativas = db.lista("SELECT id FROM \"Automation\" WHERE \"userId\" = :p0 ORDER BY status = 'ACTIVE' DESC, \"createdAt\"", userId).stream().map(x -> (String) x.get("id")).toList();
        if (ativas.isEmpty()) return;
        for (Map<String, Object> s : situacao(userId)) {
            String loja = (String) s.get("marketplace"), status = (String) s.get("status");
            if (!"error".equals(status) && !"ok".equals(status)) continue; // amarelo, pausa e parado não mudam o aviso
            String antes = db.um("SELECT status FROM \"AutomationLog\" WHERE \"automationId\" IN (:p0) AND action = 'MONITOR' AND channel = :p1 ORDER BY \"createdAt\" DESC LIMIT 1", ativas, loja)
                    .map(x -> Texto.str(x.get("status"))).orElse("OK");
            boolean erro = "error".equals(status);
            if (erro == "ERROR".equals(antes)) continue;
            String nome = Lojas.nome(loja);
            @SuppressWarnings("unchecked") List<String> det = (List<String>) s.get("details");
            String msg = erro ? s.get("title") + (det.isEmpty() ? "" : " " + String.join(" ", det)) : "Ofertas " + Lojas.da(loja) + " voltaram a sair normalmente.";
            db.insere("AutomationLog", Map.of("automationId", ativas.get(0), "channel", loja, "action", "MONITOR", "status", erro ? "ERROR" : "OK", "message", msg, "createdAt", Instant.now()));
            log.warn("[monitor] {}: {}", nome, msg);
            String oi = nomeUsuario == null || nomeUsuario.isBlank() ? "Olá!" : "Olá, " + nomeUsuario.trim().split("\\s+")[0] + "!";
            // WhatsApp (pedido do usuário em 2026-12-09: "enviar mensagem no zap quando tiver com erro"): vai para o
            // número salvo no quadro do monitor, pelo número do robô que estiver conectado.
            String zap = cfg.get("ALERT_WHATSAPP");
            if (zap != null && !zap.isBlank()) {
                String textoZap = erro
                        ? "⚠️ *" + nome + " parou de enviar ofertas*\n\n" + oi + " " + msg + "\n\nDá uma olhadinha no Monitor de Envios da tela inicial: lá está o log com o motivo. Quando voltar ao normal, eu te aviso por aqui. 😉"
                        : "✅ *" + nome + " voltou a enviar*\n\n" + oi + " " + msg + " Qualquer coisa, estou de olho. 😉";
                aviso.mensagem(textoZap);
            }
            if (para == null || !email.configurado()) continue;
            String texto = erro
                    ? oi + "\n\nPassando para avisar que as ofertas " + Lojas.da(loja) + " pararam de sair.\n\n" + msg + "\n\nDá uma olhadinha na tela inicial do Robô de Ofertas 2.0. Assim que voltar ao normal, eu te aviso por aqui. 😉"
                    : oi + "\n\nBoa notícia: " + msg + "\n\nQualquer coisa, estou de olho. 😉";
            try { email.envia(para, (erro ? "⚠️ " + nome + " sem enviar ofertas" : "✅ " + nome + " voltou a enviar") + " · Robô de Ofertas 2.0", texto, null); }
            catch (RuntimeException e) { log.error("[monitor] e-mail: {}", e.getMessage()); }
        }
    }

    /** Automações do usuário (a ativa mais antiga primeiro): é nelas que ficam as marcas do monitor no Histórico. */
    private List<String> idsDoUsuario(String userId) {
        return db.lista("SELECT id FROM \"Automation\" WHERE \"userId\" = :p0 ORDER BY status = 'ACTIVE' DESC, \"createdAt\"", userId).stream().map(x -> (String) x.get("id")).toList();
    }

    /** Quando o usuário zerou a contagem pela última vez (null = nunca). */
    public Instant zeradoEm(String userId) {
        List<String> ids = idsDoUsuario(userId);
        if (ids.isEmpty()) return null;
        return db.um("SELECT \"createdAt\" FROM \"AutomationLog\" WHERE \"automationId\" IN (:p0) AND action = 'MONITOR_RESET' ORDER BY \"createdAt\" DESC LIMIT 1", ids)
                .map(x -> (Instant) x.get("createdAt")).orElse(null);
    }

    /**
     * Zera a contagem: falhas, erros e o tempo sem envio passam a contar de agora. Nada do Histórico é apagado.
     * Também marca cada loja como "OK" para o vigia: senão ele mandaria um e-mail de "voltou" que não é verdade,
     * e se a loja continuar parada ele avisa de novo como um problema novo.
     */
    public void zera(String userId) {
        List<String> ids = idsDoUsuario(userId);
        if (ids.isEmpty()) return;
        Instant agora = Instant.now();
        db.insere("AutomationLog", Map.of("automationId", ids.get(0), "action", "MONITOR_RESET", "status", "OK", "message", "Monitor de envios zerado: falhas e erros contam a partir de agora.", "createdAt", agora));
        for (String loja : Lojas.LISTA)
            db.insere("AutomationLog", Map.of("automationId", ids.get(0), "channel", loja, "action", "MONITOR", "status", "OK", "message", "Contagem zerada pelo usuário.", "createdAt", agora));
    }

    private static Instant maior(Instant a, Instant b) { return b != null && b.isAfter(a) ? b : a; }

    private static long n(Object o) { return o instanceof Number x ? x.longValue() : 0; }

    private static String tempo(long min) {
        if (min < 60) return min + " min";
        long h = min / 60, m = min % 60;
        if (h < 48) return h + " h" + (m > 0 && h < 6 ? " " + m + " min" : "");
        return (h / 24) + " dias";
    }
}
