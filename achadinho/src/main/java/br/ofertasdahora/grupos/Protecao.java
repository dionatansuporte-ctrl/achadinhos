package br.ofertasdahora.grupos;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Cuid;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.WhatsApp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Proteção dos grupos: tira sozinho quem entra com número estrangeiro (DDI fora da lista, padrão só 55) ou com
 * número/prefixo bloqueado (ex.: 62, 63). Na hora (aviso de entrada), na varredura manual e, opcional, a cada 6 h.
 * Só nos grupos em que um número nosso é admin. Administradores e os nossos números nunca saem. Tudo fica em GroupBlock.
 */
@Service
public class Protecao {
    private static final Logger log = LoggerFactory.getLogger(Protecao.class);
    private static final Map<String, String> MOTIVO = Map.of("FOREIGN", "número estrangeiro", "PREFIX", "prefixo bloqueado", "NUMBER", "número bloqueado");
    private final Db db;
    private final WhatsApp wa;
    private final Map<String, Long> tratados = new ConcurrentHashMap<>();

    public Protecao(Db db, WhatsApp wa) {
        this.db = db;
        this.wa = wa;
        wa.aoMovimentoDeGrupo(this::aoEntrar);
    }

    public record Config(boolean enabled, boolean sweep, List<String> allowedDdi, List<String> blocked) {}

    private static String digitos(Object s) { return String.valueOf(s == null ? "" : s).replaceAll("[^0-9]", ""); }

    private static List<String> lista(Object v, List<String> padrao) {
        if (!(v instanceof List<?> l)) return padrao;
        List<String> out = new ArrayList<>();
        for (Object o : l) { String d = digitos(o); if (!d.isEmpty()) out.add(d); }
        return out;
    }

    public Config config() {
        Map<String, Object> r = db.um("SELECT * FROM \"GroupGuard\" WHERE id = 'main'").orElse(null);
        if (r == null) return new Config(true, false, List.of("55"), List.of());
        return new Config(Boolean.TRUE.equals(r.get("enabled")), Boolean.TRUE.equals(r.get("sweep")), lista(r.get("allowedDdi"), List.of("55")), lista(r.get("blocked"), List.of()));
    }

    public Config salva(boolean enabled, boolean sweep, List<String> ddis, List<String> bloqueados) {
        LinkedHashSet<String> allowed = new LinkedHashSet<>(), blocked = new LinkedHashSet<>();
        for (String d : ddis) { String x = digitos(d); if (x.length() >= 1 && x.length() <= 3) allowed.add(x); }
        for (String b : bloqueados) { String x = digitos(b); if (x.length() >= 1 && x.length() <= 15) blocked.add(x); }
        if (allowed.isEmpty()) throw new IllegalStateException("Informe pelo menos um DDI permitido (ex.: 55 para o Brasil), senão todo mundo seria removido.");
        db.executa("""
                INSERT INTO "GroupGuard" (id, enabled, sweep, "allowedDdi", blocked, "updatedAt") VALUES ('main', :p0, :p1, :p2, :p3, :p4)
                ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled, sweep = EXCLUDED.sweep, "allowedDdi" = EXCLUDED."allowedDdi", blocked = EXCLUDED.blocked, "updatedAt" = EXCLUDED."updatedAt"
                """, enabled, sweep, new br.ofertasdahora.db.Db.Json(new ArrayList<>(allowed)), new br.ofertasdahora.db.Db.Json(new ArrayList<>(blocked)), Instant.now());
        return config();
    }

    /** Por que este telefone deve ficar fora (null = pode ficar). Bloqueados valem antes do DDI permitido. */
    public static String motivo(String phone, Config c) {
        String p = digitos(phone);
        if (p.isEmpty()) return null;
        if (c.blocked().contains(p)) return "NUMBER";
        if (c.blocked().stream().anyMatch(b -> b.length() < p.length() && p.startsWith(b))) return "PREFIX";
        if (c.allowedDdi().stream().noneMatch(p::startsWith)) return "FOREIGN";
        return null;
    }

    private static String candidato(WhatsApp.InfoMembro m, Config c) {
        if (m.mine() || m.admin() || m.phone() == null) return null;
        return motivo(m.phone(), c);
    }

    public record Item(String member, String phone, String reason) {}

    private List<Map<String, Object>> removeERegistra(String groupId, String groupName, List<Item> itens) {
        if (itens.isEmpty()) return List.of();
        Map<String, String> res;
        try { res = wa.remove(groupId, itens.stream().map(Item::member).toList()); }
        catch (Exception e) { res = new HashMap<>(); for (Item i : itens) res.put(i.member(), e.getMessage() == null ? "erro" : e.getMessage()); }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Item i : itens) {
            String erro = res.getOrDefault(i.member(), "o WhatsApp não respondeu");
            boolean ok = res.containsKey(i.member()) && erro == null;
            db.executa("INSERT INTO \"GroupBlock\" (id, \"groupId\", \"groupName\", member, reason, ok, error, at) VALUES (:p0, :p1, :p2, :p3, :p4, :p5, :p6, :p7)",
                    Cuid.novo(), groupId, groupName, i.phone(), i.reason(), ok, erro, Instant.now());
            log.info("[proteção] {} +{} do grupo {} ({}){}", ok ? "removeu" : "não conseguiu remover", i.phone(), groupName == null ? groupId : groupName, MOTIVO.get(i.reason()), erro != null ? ": " + erro : "");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("member", i.member()); m.put("phone", i.phone()); m.put("reason", i.reason()); m.put("ok", ok); if (erro != null) m.put("error", erro);
            out.add(m);
        }
        return out;
    }

    /** Alguém entrou: confere e, se for o caso, remove na hora. */
    private void aoEntrar(WhatsApp.Movimento m) {
        if (!"LINK".equals(m.kind()) && !"ADDED".equals(m.kind())) return;
        if (Instant.now().toEpochMilli() - m.at().toEpochMilli() > 60 * 60_000) return; // aviso velho: a varredura cuida
        String chave = m.groupId() + "|" + m.member();
        Long ult = tratados.get(chave);
        if (ult != null && System.currentTimeMillis() - ult < 2 * 60_000) return; // o mesmo aviso chega por cada número nosso
        tratados.put(chave, System.currentTimeMillis());
        if (tratados.size() > 5000) tratados.entrySet().removeIf(e -> System.currentTimeMillis() - e.getValue() > 10 * 60_000);
        Config c = config();
        if (!c.enabled() || wa.ehNosso(m.member())) return;
        String phone = m.member().endsWith("@s.whatsapp.net") ? digitos(m.member().split("@")[0]) : "";
        String reason = null, nome = null;
        try {
            WhatsApp.MembrosGrupo g = wa.membrosParaProtecao(m.groupId());
            // Grupo de outra pessoa (nenhum número nosso é admin): não dá para remover, nem é nosso para proteger.
            if (!g.admin()) return;
            nome = g.name();
            String k = m.member().split("@")[0];
            WhatsApp.InfoMembro info = g.members().stream().filter(x -> x.id().split("@")[0].equals(k) || k.equals(x.phone())).findFirst().orElse(null);
            if (info != null) { reason = candidato(info, c); if (info.phone() != null) phone = info.phone(); }
            else if (!phone.isEmpty()) reason = motivo(phone, c);
        } catch (Exception e) {
            if (phone.isEmpty()) { log.warn("[proteção] não consegui conferir quem entrou em {}: {}", m.groupId(), e.getMessage()); return; }
            reason = motivo(phone, c);
        }
        if (reason == null || phone.isEmpty()) return;
        removeERegistra(m.groupId(), nome, List.of(new Item(m.member(), phone, reason)));
    }

    /** Lista quem deveria sair de um grupo (ou de todos). remove=true já remove, nos grupos em que somos admin. */
    public Map<String, Object> varre(String groupId, boolean remove) {
        Config c = config();
        List<String[]> grupos = new ArrayList<>();
        if (groupId != null) grupos.add(new String[]{groupId, groupId});
        else for (WhatsApp.Grupo g : wa.grupos()) grupos.add(new String[]{g.id(), g.name()});
        int scanned = 0;
        List<Map<String, Object>> hits = new ArrayList<>(), errors = new ArrayList<>(), removed = new ArrayList<>();
        for (int i = 0; i < grupos.size(); i++) {
            String[] g = grupos.get(i);
            if (i > 0) try { Thread.sleep(300 + (long) (Math.random() * 400)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            WhatsApp.MembrosGrupo gm;
            try { gm = wa.membrosParaProtecao(g[0]); }
            catch (Exception e) { errors.add(Map.of("groupId", g[0], "groupName", g[1], "error", e.getMessage() == null ? "erro" : e.getMessage())); continue; }
            scanned++;
            List<Map<String, Object>> h = new ArrayList<>();
            for (WhatsApp.InfoMembro m : gm.members()) {
                String r = candidato(m, c);
                if (r == null) continue;
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("groupId", g[0]); x.put("groupName", gm.name()); x.put("member", m.id()); x.put("phone", m.phone()); x.put("name", m.name()); x.put("reason", r); x.put("admin", gm.admin());
                h.add(x);
            }
            hits.addAll(h);
            if (remove && !h.isEmpty() && gm.admin()) {
                List<Map<String, Object>> res = removeERegistra(g[0], gm.name(), h.stream().map(x -> new Item((String) x.get("member"), (String) x.get("phone"), (String) x.get("reason"))).toList());
                for (Map<String, Object> x : h) {
                    Map<String, Object> r = res.stream().filter(y -> y.get("member").equals(x.get("member"))).findFirst().orElse(Map.of());
                    Map<String, Object> y = new LinkedHashMap<>(x); y.put("ok", Boolean.TRUE.equals(r.get("ok"))); if (r.get("error") != null) y.put("error", r.get("error"));
                    removed.add(y);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scanned", scanned); out.put("hits", hits); out.put("errors", errors); out.put("removed", removed);
        return out;
    }

    /** Remove uma pessoa escolhida na tela (depois de uma verificação). */
    public Map<String, Object> removeUm(String groupId, String member, String reason) throws Exception {
        WhatsApp.MembrosGrupo g = null;
        try { g = wa.membrosParaProtecao(groupId); } catch (Exception ignorado) { }
        String k = member.split("@")[0];
        WhatsApp.InfoMembro info = g == null ? null : g.members().stream().filter(x -> x.id().split("@")[0].equals(k) || k.equals(x.phone())).findFirst().orElse(null);
        if (info != null && (info.mine() || info.admin())) throw new IllegalStateException("Esse membro é administrador (ou um número nosso) e não sai por aqui.");
        String phone = info != null && info.phone() != null ? info.phone() : member.endsWith("@s.whatsapp.net") ? digitos(k) : member;
        return removeERegistra(groupId, g == null ? null : g.name(), List.of(new Item(member, phone, reason))).get(0);
    }

    /** O que a tela mostra: configuração, últimas remoções e totais. */
    public Map<String, Object> quadro() {
        Config c = config();
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("enabled", c.enabled()); cfg.put("sweep", c.sweep()); cfg.put("allowedDdi", c.allowedDdi()); cfg.put("blocked", c.blocked());
        Instant inicioDia = LocalDate.now(ZoneId.of("America/Sao_Paulo")).atStartOfDay(ZoneId.of("America/Sao_Paulo")).toInstant();
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", db.numero("SELECT count(*) FROM \"GroupBlock\" WHERE ok"));
        counts.put("today", db.numero("SELECT count(*) FROM \"GroupBlock\" WHERE ok AND at >= :p0", inicioDia));
        counts.put("failed", db.numero("SELECT count(*) FROM \"GroupBlock\" WHERE NOT ok AND at >= :p0", Instant.now().minusSeconds(7 * 86400L)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("config", cfg);
        out.put("blocks", db.lista("SELECT * FROM \"GroupBlock\" ORDER BY at DESC LIMIT 150"));
        out.put("counts", counts);
        return out;
    }

    /** Varredura automática a cada 6 h, se ligada e com número conectado. */
    @Scheduled(fixedDelay = 6 * 60 * 60_000L, initialDelay = 6 * 60 * 60_000L)
    public void varreduraAutomatica() {
        try {
            Config c = config();
            if (!c.enabled() || !c.sweep() || !wa.algumConectado()) return;
            Map<String, Object> r = varre(null, true);
            long ok = Texto.lista(r.get("removed")).stream().filter(x -> Boolean.TRUE.equals(Texto.mapa(x).get("ok"))).count();
            if (ok > 0) log.info("[proteção] varredura automática: {} removido(s) de {} grupo(s).", ok, r.get("scanned"));
        } catch (RuntimeException e) { log.warn("[proteção] varredura automática falhou: {}", e.getMessage()); }
    }
}
