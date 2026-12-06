package br.ofertasdahora.grupos;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.ofertas.Agenda;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;

/**
 * Quantas pessoas entraram e saíram de cada grupo, por dia e por semana. Cada aviso vira uma linha em
 * GroupMemberEvent (gravada pelo módulo de WhatsApp); a conta é feita na hora de mostrar.
 */
@Service
public class Crescimento {
    public static final Map<String, String> PERIODOS = Map.of("today", "Hoje", "yesterday", "Ontem", "7d", "Últimos 7 dias", "30d", "Últimos 30 dias");
    private static final Map<String, String> CHAVE = Map.of("LINK", "link", "ADDED", "added", "LEFT", "left", "REMOVED", "removed");
    private final Db db;

    public Crescimento(Db db) { this.db = db; }

    private static Map<String, Object> vazio() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("link", 0); m.put("added", 0); m.put("left", 0); m.put("removed", 0);
        return m;
    }

    private static void soma(Map<String, Object> m, String k) { m.put(k, (Integer) m.get(k) + 1); }

    /** `meus`: só esses grupos aparecem (pedido do usuário em 2026-12-06: grupos de outras pessoas não entram). */
    public Map<String, Object> quadro(String period, String groupId, Map<String, String> nomes, Set<String> meus) {
        ZoneId z = ZoneId.of(Agenda.TZ);
        LocalDate hoje = LocalDate.now(z);
        int dias = switch (period) { case "today" -> 0; case "yesterday" -> 1; case "7d" -> 6; default -> 29; };
        Instant from = hoje.minusDays(dias).atStartOfDay(z).toInstant();
        Instant to = "yesterday".equals(period) ? hoje.atStartOfDay(z).toInstant() : Instant.now().plusSeconds(60);
        Map<String, Map<String, Object>> porGrupo = new LinkedHashMap<>();
        Map<String, Map<String, Object>> porDia = new LinkedHashMap<>();
        for (LocalDate d = hoje.minusDays(dias); !d.atStartOfDay(z).toInstant().isAfter(to.minusSeconds(1)) && !d.isAfter(hoje); d = d.plusDays(1)) {
            if ("yesterday".equals(period) && !d.isBefore(hoje)) break;
            porDia.put(d.toString(), vazio());
        }
        for (Map<String, Object> e : db.lista("SELECT \"groupId\", \"groupName\", kind, at FROM \"GroupMemberEvent\" WHERE at >= :p0 AND at < :p1", from, to)) {
            String k = CHAVE.get(String.valueOf(e.get("kind")));
            if (k == null) continue;
            String gid = (String) e.get("groupId");
            if (!meus.contains(gid)) continue;
            Map<String, Object> g = porGrupo.computeIfAbsent(gid, x -> { Map<String, Object> m = vazio(); m.put("name", null); return m; });
            if (e.get("groupName") != null) g.put("name", e.get("groupName"));
            soma(g, k);
            if (groupId != null && !groupId.equals(gid)) continue;
            Map<String, Object> d = porDia.get(((Instant) e.get("at")).atZone(z).toLocalDate().toString());
            if (d != null) soma(d, k);
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        porGrupo.forEach((id, g) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.putAll(g);
            m.put("name", nomes.getOrDefault(id, g.get("name") != null ? String.valueOf(g.get("name")) : "Grupo sem nome"));
            groups.add(m);
        });
        // Grupos atuais sem nenhum movimento também aparecem, com zero.
        nomes.forEach((id, nome) -> { if (meus.contains(id) && !porGrupo.containsKey(id)) { Map<String, Object> m = new LinkedHashMap<>(); m.put("id", id); m.put("name", nome); m.putAll(vazio()); groups.add(m); } });
        groups.sort((a, b) -> {
            int d = ((Integer) b.get("link") + (Integer) b.get("added")) - ((Integer) a.get("link") + (Integer) a.get("added"));
            return d != 0 ? d : String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name")));
        });
        List<Map<String, Object>> days = new ArrayList<>();
        porDia.forEach((d, c) -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("day", d); m.putAll(c); days.add(m); });
        Collections.reverse(days);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", period); out.put("groups", groups); out.put("days", days);
        out.put("trackingSince", db.um("SELECT at FROM \"GroupMemberEvent\" ORDER BY at LIMIT 1").map(r -> r.get("at")).orElse(null));
        return out;
    }
}
