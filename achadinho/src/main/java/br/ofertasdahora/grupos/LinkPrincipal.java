package br.ofertasdahora.grupos;

import br.ofertasdahora.cupons.Cupons;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.WhatsApp;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Link principal do grupo: o link de cupons/ofertas da loja com o rastreio do afiliado (venda indireta), num bloco
 * no fim da descrição do grupo (trocado inteiro ao reaplicar). Os links são os da tela Cupons; a loja de cada grupo
 * vem das automações que usam o grupo. Só a descrição (a biblioteca de WhatsApp do Java não fixa mensagens).
 */
@Service
public class LinkPrincipal {
    private static final String CABECALHO = "🛒 *Compre pelos links do grupo e garanta as ofertas:*";
    private static final List<String> LOJAS = List.of("MERCADO_LIVRE", "SHOPEE", "AMAZON");
    private final Db db;
    private final Cupons cupons;
    private final WhatsApp wa;

    public LinkPrincipal(Db db, Cupons cupons, WhatsApp wa) {
        this.db = db; this.cupons = cupons; this.wa = wa;
    }

    private record LinkLoja(String marketplace, String link) {}

    /** Links da loja de cada grupo: canalId → [{loja, link}]. Só lojas com link cadastrado em Cupons. */
    private Map<String, List<LinkLoja>> porCanal(String userId) {
        Map<String, List<LinkLoja>> out = new HashMap<>();
        List<Map<String, Object>> sch = db.lista("SELECT marketplace, link FROM \"CouponSchedule\" WHERE \"userId\" = :p0", userId);
        for (String m : LOJAS) {
            String link = sch.stream().filter(s -> m.equals(s.get("marketplace"))).map(s -> Texto.str(s.get("link"))).filter(l -> l != null && !l.isBlank()).findFirst().orElse(null);
            if (link == null) continue;
            for (String id : cupons.canaisDaLoja(userId, m)) out.computeIfAbsent(id, k -> new ArrayList<>()).add(new LinkLoja(m, link.trim()));
        }
        return out;
    }

    static String bloco(List<LinkLoja> links) {
        List<String> l = new ArrayList<>(List.of(CABECALHO));
        for (LinkLoja x : links) l.add(Lojas.icone(x.marketplace) + " " + Lojas.nome(x.marketplace) + " 👉 " + x.link);
        return String.join("\n", l);
    }

    /** Descrição nova: o que já havia (sem um bloco nosso anterior) + o bloco de links. */
    static String junta(String atual, String bloco) {
        int i = atual.indexOf(CABECALHO);
        String fica = (i >= 0 ? atual.substring(0, i) : atual).trim();
        return fica.isEmpty() ? bloco : fica + "\n\n" + bloco;
    }

    /** Quadro da tela Canais: cada grupo com a loja, e os grupos em que o robô está mas que ainda não são canal. */
    public Map<String, Object> quadro(String userId, List<WhatsApp.Grupo> gruposWa) {
        List<Map<String, Object>> canais = db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination LIKE '%@g.us' ORDER BY name", userId);
        Map<String, List<LinkLoja>> links = porCanal(userId);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map<String, Object> c : canais) {
            Map<String, Object> p = Texto.mapa(Texto.mapa(c.get("configJson")).get("mainLinkPin"));
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("channelId", c.get("id")); g.put("name", c.get("name")); g.put("enabled", c.get("enabled"));
            g.put("stores", links.getOrDefault((String) c.get("id"), List.of()).stream().map(l -> Lojas.nome(l.marketplace)).toList());
            g.put("pinnedAt", p.get("at")); g.put("renewAt", p.get("renewAt"));
            groups.add(g);
        }
        Set<String> conhecidos = new HashSet<>();
        for (Map<String, Object> c : canais) conhecidos.add((String) c.get("destination"));
        List<Map<String, Object>> fora = new ArrayList<>();
        for (WhatsApp.Grupo g : gruposWa) {
            if (conhecidos.contains(g.id())) continue;
            if (!g.sessions().isEmpty() && g.sessions().stream().allMatch(WhatsApp.DESCARTAVEL::equals)) continue;
            fora.add(Map.of("id", g.id(), "name", g.name(), "admin", !g.admins().isEmpty()));
        }
        return Map.of("groups", groups, "unregistered", fora);
    }

    /** Põe o bloco de links na descrição dos grupos informados (ou de todos os ativos). */
    public List<Map<String, Object>> aplica(String userId, List<String> channelIds) {
        List<Map<String, Object>> canais = channelIds == null || channelIds.isEmpty()
                ? db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination LIKE '%@g.us' AND enabled ORDER BY name", userId)
                : db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination LIKE '%@g.us' AND id IN (:p1) ORDER BY name", userId, channelIds);
        Map<String, List<LinkLoja>> links = porCanal(userId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : canais) {
            String id = (String) c.get("id"), nome = (String) c.get("name");
            List<LinkLoja> meus = links.getOrDefault(id, List.of());
            if (meus.isEmpty()) { out.add(resultado(id, nome, false, "Nenhum link cadastrado em Cupons para a loja deste grupo.")); continue; }
            try {
                String dest = (String) c.get("destination");
                String atual = wa.infoGrupo(dest, null).desc();
                String nova = junta(atual, bloco(meus));
                if (!nova.equals(atual.trim())) wa.mudaDescricao(dest, nova, null);
                out.add(resultado(id, nome, true, "Link de " + String.join(" e ", meus.stream().map(l -> Lojas.nome(l.marketplace)).toList()) + " na descrição do grupo."));
            } catch (Exception e) {
                String m = e.getMessage() == null ? "erro" : e.getMessage();
                out.add(resultado(id, nome, false, m.matches("(?is).*(not-authorized|forbidden|403|admin).*") ? "O robô precisa ser administrador do grupo para mudar a descrição." : m));
            }
        }
        return out;
    }

    private static Map<String, Object> resultado(String id, String nome, boolean ok, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channelId", id); m.put("name", nome); m.put("ok", ok); m.put("message", msg);
        return m;
    }
}
