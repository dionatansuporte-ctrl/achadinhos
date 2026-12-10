package br.ofertasdahora.cupons;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Busca;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.ofertas.Agenda;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Cupons da Shopee, do Mercado Livre e da Amazon: nenhuma loja expõe cupom por API, então o usuário cadastra
 * (ou importa do Telegram). "Listão": uma mensagem por loja com os cupons válidos, a cada everyMinutes na janela
 * do dia; com inProducts, o cupom também entra na linha "Cupom" das mensagens de produto.
 */
@Service
public class Cupons {
    private final Db db;

    public Cupons(Db db) { this.db = db; }

    /** Fim do dia informado ("2026-09-30") em São Paulo. Aceita também ISO completo. */
    public static Instant validade(String v) {
        if (v == null || v.isBlank()) return null;
        if (v.matches("\\d{4}-\\d{2}-\\d{2}")) return LocalDate.parse(v).atTime(23, 59, 59).atZone(ZoneId.of(Agenda.TZ)).toInstant();
        try { return Instant.parse(v); } catch (Exception e) {
            try { return OffsetDateTime.parse(v).toInstant(); } catch (Exception e2) { return null; }
        }
    }

    public static boolean vencido(Map<String, Object> c) {
        Instant v = (Instant) c.get("validUntil");
        return v != null && v.isBefore(Instant.now());
    }

    public static boolean usavel(Map<String, Object> c) { return Boolean.TRUE.equals(c.get("enabled")) && !vencido(c); }

    /** Para o painel: minPrice numérico e "expired". */
    public static Map<String, Object> visao(Map<String, Object> c) {
        Map<String, Object> v = new LinkedHashMap<>(c);
        v.put("minPrice", Texto.numero(c.get("minPrice")));
        v.put("expired", vencido(c));
        return v;
    }

    private static String dataCurta(Instant d) { return DateTimeFormatter.ofPattern("dd/MM").format(d.atZone(ZoneId.of(Agenda.TZ))); }

    /** Uma linha do listão: "🏷️ *CODIGO*: 10% OFF acima de R$ 79 (até 30/09)". */
    public static String linha(Map<String, Object> c) {
        String desc = Texto.str(c.get("description")) == null ? "" : Texto.str(c.get("description")).trim();
        Double min = Texto.numero(c.get("minPrice"));
        if (desc.isEmpty() && min != null && min > 0) desc = "compra mínima " + Texto.brl(min);
        Instant v = (Instant) c.get("validUntil");
        return "🏷️ *" + c.get("code") + "*" + (desc.isEmpty() ? "" : ": " + desc) + (v != null ? " (até " + dataCurta(v) + ")" : "");
    }

    public static String mensagemListao(String marketplace, List<Map<String, Object>> coupons, String link) {
        String store = Lojas.nome(marketplace);
        List<String> lines = new ArrayList<>();
        lines.add("🎟️ *Cupons " + store + "*");
        if (coupons.isEmpty()) lines.add("💛 Veja os cupons do dia 👇"); else for (Map<String, Object> c : coupons) lines.add(linha(c));
        lines.add(link != null && !link.isBlank() ? "🛒 *Resgatar: " + store + "* 👇" : "");
        lines.add(link == null ? "" : link);
        lines.add("");
        lines.add("⚠️ Cupons têm quantidade limitada e podem acabar antes do prazo.");
        return String.join("\n", lines).replaceAll("\n{3,}", "\n\n").strip();
    }

    public static Map<String, Object> cartaoListao(String marketplace, int n, String link) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("url", link);
        c.put("title", "Cupons " + Lojas.nome(marketplace));
        c.put("description", n > 0 ? (n == 1 ? "1 cupom ativo" : n + " cupons ativos") + " · toque para resgatar" : "Toque para ver os cupons do dia");
        return c;
    }

    public List<Map<String, Object>> usaveis(String userId, String marketplace) {
        return db.lista("SELECT * FROM \"Coupon\" WHERE \"userId\" = :p0 AND marketplace = :p1 AND enabled ORDER BY \"createdAt\"", userId, marketplace).stream().filter(Cupons::usavel).toList();
    }

    /** Cupons que podem entrar nas mensagens de produto, já filtrados por validade. */
    public List<Map<String, Object>> paraProdutos(String userId) {
        return db.lista("SELECT * FROM \"Coupon\" WHERE \"userId\" = :p0 AND enabled AND \"inProducts\"", userId).stream().filter(Cupons::usavel).toList();
    }

    /** Cupom para um produto: mesma loja, compra mínima atingida; entre vários, o de maior compra mínima. */
    public static String escolhe(List<Map<String, Object>> coupons, String marketplace, Double price) {
        return coupons.stream()
                .filter(c -> marketplace != null && marketplace.equals(c.get("marketplace")))
                .filter(c -> { Double min = Texto.numero(c.get("minPrice")); return min == null || (price != null && price >= min); })
                .max(Comparator.comparingDouble(c -> { Double m = Texto.numero(c.get("minPrice")); return m == null ? 0 : m; }))
                .map(c -> (String) c.get("code")).orElse(null);
    }

    /** Grupos de uma loja: os que as automações ativas daquela loja usam (sem grupo marcado = todos os ativos). */
    public List<String> canaisDaLoja(String userId, String marketplace) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        boolean all = false;
        for (Map<String, Object> a : db.lista("SELECT \"rulesJson\", \"scheduleJson\" FROM \"Automation\" WHERE \"userId\" = :p0 AND status = 'ACTIVE'", userId)) {
            Map<String, Object> rules = Texto.mapa(a.get("rulesJson"));
            List<String> mkts = Busca.temBusca(rules) ? Busca.lojas(Texto.mapa(rules.get("shopeeSearch"))) : Collections.singletonList(Texto.str(rules.get("marketplace")));
            if (!mkts.contains(marketplace)) continue;
            List<String> picked = Texto.listaTexto(Texto.mapa(a.get("scheduleJson")).get("channelIds"));
            if (!picked.isEmpty()) ids.addAll(picked); else all = true;
        }
        if (all) for (Map<String, Object> c : db.lista("SELECT id FROM \"Channel\" WHERE \"userId\" = :p0 AND enabled", userId)) ids.add((String) c.get("id"));
        return new ArrayList<>(ids);
    }

    /** Grupos que recebem o listão: os marcados na agenda ou, sem marcação, os da loja + Telegram "automático". */
    public List<Map<String, Object>> canaisDaAgenda(Map<String, Object> sch) {
        String userId = (String) sch.get("userId"), marketplace = String.valueOf(sch.get("marketplace"));
        List<String> explicit = Texto.listaTexto(sch.get("channelIds"));
        if (!explicit.isEmpty()) return db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND enabled AND id IN (:p1) ORDER BY name", userId, explicit);
        List<String> picked = canaisDaLoja(userId, marketplace);
        if (picked.isEmpty()) picked = List.of("-");
        return db.lista("""
                SELECT * FROM "Channel" WHERE "userId" = :p0 AND enabled
                AND (id IN (:p1) OR (type = 'TELEGRAM' AND ("configJson"->>'allAutomations') = 'true')) ORDER BY name""", userId, picked);
    }

    /** Agenda do listão por loja; cria com os padrões na primeira vez. */
    public Map<String, Object> agenda(String userId, String marketplace) {
        Optional<Map<String, Object>> s = db.um("SELECT * FROM \"CouponSchedule\" WHERE \"userId\" = :p0 AND marketplace = :p1", userId, marketplace);
        if (s.isPresent()) return s.get();
        String id = db.insere("CouponSchedule", Map.of("userId", userId, "marketplace", marketplace, "createdAt", Instant.now(), "updatedAt", Instant.now()));
        return db.um("SELECT * FROM \"CouponSchedule\" WHERE id = :p0", id).orElseThrow();
    }

    /** Toda mensagem enviada pertence a uma automação; os listões ficam numa fixa "Cupons" por usuário. */
    public String automacaoCupons(String userId) {
        Optional<Map<String, Object>> a = db.um("SELECT id FROM \"Automation\" WHERE \"userId\" = :p0 AND name = 'Cupons'", userId);
        if (a.isPresent()) return (String) a.get().get("id");
        return db.insere("Automation", Map.of("userId", userId, "name", "Cupons", "description", "Listões de cupom enviados pela tela Cupons",
                "template", "{{title}}", "status", "ACTIVE", "createdAt", Instant.now(), "updatedAt", Instant.now()));
    }

    /** Coloca o listão na fila para os grupos da agenda. Devolve quantos grupos. */
    public int enviaListao(Map<String, Object> sch, boolean manual) {
        String userId = (String) sch.get("userId"), marketplace = String.valueOf(sch.get("marketplace"));
        String link = Texto.str(sch.get("link"));
        List<Map<String, Object>> coupons = usaveis(userId, marketplace);
        if (coupons.isEmpty() && Texto.vazio(link)) throw new IllegalStateException("Nenhum cupom válido de " + Lojas.nome(marketplace) + " e nenhum link para enviar.");
        List<Map<String, Object>> channels = canaisDaAgenda(sch);
        if (channels.isEmpty()) throw new IllegalStateException("Nenhum grupo de " + Lojas.nome(marketplace) + ": marque os grupos na agenda do listão ou use-os numa automação " + Lojas.nome(marketplace) + " ativa.");
        String automationId = automacaoCupons(userId);
        String text = mensagemListao(marketplace, coupons, link);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", "Cupons " + Lojas.nome(marketplace));
        payload.put("text", text);
        payload.put("affiliateUrl", link == null ? "" : link);
        if (!Texto.vazio(link)) payload.put("card", cartaoListao(marketplace, coupons.size(), link));
        // Shopee e Mercado Livre: imagem de cupom para destacar (pedido do usuário em 2026-12-10). No grupo vai como
        // foto grande com o listão na legenda ("fotoGrande"), não como cartão de link com a foto pequena ao lado.
        String imagem = CupomImagem.url(marketplace);
        if (imagem != null) { payload.put("imageUrl", imagem); payload.put("fotoGrande", true); }
        for (Map<String, Object> ch : channels) {
            db.insere("PromotionJob", Map.of("automationId", automationId, "channelId", ch.get("id"), "scheduledAt", Instant.now(), "status", "PENDING", "payloadJson", payload, "createdAt", Instant.now()));
        }
        db.atualiza("CouponSchedule", (String) sch.get("id"), Map.of("lastSentAt", Instant.now(), "updatedAt", Instant.now()));
        db.insere("AutomationLog", Map.of("automationId", automationId, "action", "RUN", "status", "OK", "createdAt", Instant.now(),
                "message", "Listão " + Lojas.nome(marketplace) + " com " + coupons.size() + " cupom(ns) para " + channels.size() + " grupo(s)" + (manual ? ", envio pelo botão" : "") + "."));
        return channels.size();
    }

    /** Resposta da tela Cupons: cupons e agenda de cada loja. */
    public Map<String, Object> painel(String userId) {
        List<Map<String, Object>> coupons = db.lista("SELECT * FROM \"Coupon\" WHERE \"userId\" = :p0 ORDER BY marketplace, \"createdAt\"", userId).stream().map(Cupons::visao).toList();
        Map<String, Object> schedules = new LinkedHashMap<>();
        for (String m : Lojas.LISTA) {
            Map<String, Object> sch = new LinkedHashMap<>(agenda(userId, m));
            List<Map<String, Object>> usable = coupons.stream().filter(c -> m.equals(c.get("marketplace")) && Boolean.TRUE.equals(c.get("enabled")) && !Boolean.TRUE.equals(c.get("expired"))).toList();
            List<Map<String, Object>> groups = new ArrayList<>();
            for (Map<String, Object> ch : canaisDaAgenda(sch)) groups.add(Map.of("id", ch.get("id"), "name", ch.get("name")));
            sch.put("usable", usable.size());
            sch.put("groups", groups);
            sch.put("text", mensagemListao(m, usable, Texto.str(sch.get("link"))));
            Map<String, Object> ag = new HashMap<>();
            ag.put("everyMinutes", sch.get("everyMinutes")); ag.put("startTime", sch.get("startTime")); ag.put("endTime", sch.get("endTime"));
            sch.put("next", Agenda.descreve(ag));
            schedules.put(m, sch);
        }
        return Map.of("coupons", coupons, "schedules", schedules);
    }
}
