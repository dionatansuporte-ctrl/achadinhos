package br.ofertasdahora.lojas;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.ofertas.Agenda;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Vendas e comissões da Shopee (conversionReport) para o Dashboard; ML e Amazon só apontam para o portal. Cache de 10 min. */
@Service
public class Relatorios {
    private static final long TTL_MS = 10 * 60_000;
    private final Shopee shopee;
    private final Db db;
    private final Map<String, Object[]> cache = new ConcurrentHashMap<>();

    public Relatorios(Shopee shopee, Db db) {
        this.shopee = shopee;
        this.db = db;
    }

    public void limpaCache() { cache.clear(); }

    private static Instant[] periodo(String period) {
        ZoneId z = ZoneId.of(Agenda.TZ);
        ZonedDateTime now = ZonedDateTime.now(z);
        ZonedDateTime dia = now.toLocalDate().atStartOfDay(z);
        ZonedDateTime mes = now.toLocalDate().withDayOfMonth(1).atStartOfDay(z);
        return switch (period) {
            case "today" -> new Instant[]{dia.toInstant(), now.toInstant()};
            case "7d" -> new Instant[]{dia.minusDays(6).toInstant(), now.toInstant()};
            case "month" -> new Instant[]{mes.toInstant(), now.toInstant()};
            case "prev_month" -> new Instant[]{mes.minusMonths(1).toInstant(), mes.toInstant().minusMillis(1)};
            default -> new Instant[]{dia.minusDays(29).toInstant(), now.toInstant()};
        };
    }

    private static double round(double n) { return Math.round(n * 100) / 100.0; }

    private static Map<String, Object> por(List<Shopee.Venda> sales, Set<String> st) {
        List<Shopee.Venda> rows = sales.stream().filter(s -> st.contains(s.status)).toList();
        Set<String> orders = new HashSet<>();
        int items = 0; double com = 0;
        for (Shopee.Venda s : rows) { orders.add(s.orderId.isEmpty() ? s.conversionId : s.orderId); items += s.qty; com += s.commission; }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orders", orders.size()); m.put("items", items); m.put("commission", round(com));
        return m;
    }

    private static Map<String, Object> venda(Shopee.Venda s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("conversionId", s.conversionId); m.put("orderId", s.orderId); m.put("purchaseTime", s.purchaseTime); m.put("status", s.status);
        m.put("itemId", s.itemId); m.put("itemName", s.itemName); m.put("imageUrl", s.imageUrl); m.put("qty", s.qty); m.put("itemPrice", s.itemPrice);
        m.put("commission", s.commission); m.put("origin", s.origin);
        return m;
    }

    private Map<String, Object> resume(List<Shopee.Venda> sales) {
        Set<String> orders = new HashSet<>();
        for (Shopee.Venda s : sales) orders.add(s.orderId.isEmpty() ? s.conversionId : s.orderId);
        Map<String, Object> total = por(sales, Set.of("COMPLETED", "PENDING", "UNPAID", "OTHER"));
        Map<String, Map<String, Object>> top = new LinkedHashMap<>();
        for (Shopee.Venda s : sales) {
            if ("CANCELLED".equals(s.status)) continue;
            Map<String, Object> cur = top.computeIfAbsent(s.itemId, k -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("itemId", s.itemId); m.put("itemName", s.itemName); m.put("imageUrl", s.imageUrl); m.put("qty", 0); m.put("commission", 0.0); return m; });
            cur.put("qty", (Integer) cur.get("qty") + s.qty);
            cur.put("commission", round((Double) cur.get("commission") + s.commission));
        }
        List<Map<String, Object>> topList = new ArrayList<>(top.values());
        topList.sort((a, b) -> Double.compare((Double) b.get("commission"), (Double) a.get("commission")));
        List<Shopee.Venda> recent = new ArrayList<>(sales);
        recent.sort((a, b) -> b.purchaseTime.compareTo(a.purchaseTime));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("available", true);
        r.put("orders", orders.size()); r.put("items", total.get("items")); r.put("commission", total.get("commission"));
        r.put("confirmed", por(sales, Set.of("COMPLETED")));
        r.put("pending", por(sales, Set.of("PENDING", "UNPAID", "OTHER")));
        r.put("cancelled", por(sales, Set.of("CANCELLED")));
        r.put("top", topList.size() > 5 ? topList.subList(0, 5) : topList);
        r.put("recent", (recent.size() > 15 ? recent.subList(0, 15) : recent).stream().map(Relatorios::venda).toList());
        r.put("origins", porOrigem(sales));
        return r;
    }

    /** Quem gerou cada pedido: "g<canal>" (grupo) ou "c<cliente>"; sem marcador cai em "Sem identificação". */
    private List<Map<String, Object>> porOrigem(List<Shopee.Venda> sales) {
        class Row { String origin, kind; Set<String> orders = new HashSet<>(); int items; double commission; Map<String, Map<String, Object>> products = new LinkedHashMap<>(); }
        Map<String, Row> rows = new LinkedHashMap<>();
        for (Shopee.Venda s : sales) {
            if ("CANCELLED".equals(s.status)) continue;
            String origin = s.origin == null ? "" : s.origin;
            Row r = rows.computeIfAbsent(origin, k -> { Row x = new Row(); x.origin = origin; x.kind = origin.startsWith("g") ? "GROUP" : origin.startsWith("c") ? "CUSTOMER" : "UNKNOWN"; return x; });
            r.orders.add(s.orderId.isEmpty() ? s.conversionId : s.orderId); r.items += s.qty; r.commission = round(r.commission + s.commission);
            Map<String, Object> p = r.products.computeIfAbsent(s.itemId, k -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("itemId", s.itemId); m.put("itemName", s.itemName); m.put("imageUrl", s.imageUrl); m.put("qty", 0); return m; });
            p.put("qty", (Integer) p.get("qty") + s.qty);
        }
        List<String> gids = rows.values().stream().filter(r -> r.kind.equals("GROUP")).map(r -> r.origin.substring(1)).toList();
        List<String> cids = rows.values().stream().filter(r -> r.kind.equals("CUSTOMER")).map(r -> r.origin.substring(1)).toList();
        Map<String, String> chName = new HashMap<>(), cuName = new HashMap<>();
        if (!gids.isEmpty()) for (Map<String, Object> c : db.lista("SELECT id, name FROM \"Channel\" WHERE id IN (:p0)", gids)) chName.put((String) c.get("id"), (String) c.get("name"));
        if (!cids.isEmpty()) for (Map<String, Object> c : db.lista("SELECT id, \"givenName\", name, phone FROM \"Customer\" WHERE id IN (:p0)", cids)) {
            Object n = c.get("givenName") != null ? c.get("givenName") : c.get("name") != null ? c.get("name") : c.get("phone") != null ? c.get("phone") : "Cliente";
            cuName.put((String) c.get("id"), String.valueOf(n));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Row r : rows.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("origin", r.origin); m.put("kind", r.kind);
            m.put("name", r.kind.equals("GROUP") ? chName.getOrDefault(r.origin.substring(1), "Grupo removido") : r.kind.equals("CUSTOMER") ? cuName.getOrDefault(r.origin.substring(1), "Cliente removido") : "Sem identificação");
            m.put("orders", r.orders.size()); m.put("items", r.items); m.put("commission", r.commission);
            List<Map<String, Object>> ps = new ArrayList<>(r.products.values());
            ps.sort((a, b) -> (Integer) b.get("qty") - (Integer) a.get("qty"));
            m.put("products", ps);
            out.add(m);
        }
        out.sort((a, b) -> {
            int ua = a.get("kind").equals("UNKNOWN") ? 1 : 0, ub = b.get("kind").equals("UNKNOWN") ? 1 : 0;
            if (ua != ub) return ua - ub;
            int d = (Integer) b.get("orders") - (Integer) a.get("orders");
            return d != 0 ? d : Double.compare((Double) b.get("commission"), (Double) a.get("commission"));
        });
        return out;
    }

    public Map<String, Object> vendas(String period) {
        Object[] hit = cache.get(period);
        if (hit != null && System.currentTimeMillis() - (Long) hit[0] < TTL_MS) {
            @SuppressWarnings("unchecked") Map<String, Object> d = new LinkedHashMap<>((Map<String, Object>) hit[1]);
            d.put("cached", true);
            return d;
        }
        Instant[] faixa = periodo(period);
        Map<String, Object> sh;
        if (!shopee.configurada()) sh = Map.of("available", false, "reason", "Shopee não configurada em Configurações.");
        else {
            try { sh = resume(shopee.vendas(faixa[0], faixa[1])); }
            catch (RuntimeException e) { sh = Map.of("available", false, "reason", e.getMessage() == null ? "Falha na Shopee." : e.getMessage()); }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("period", period); data.put("start", faixa[0]); data.put("end", faixa[1]);
        data.put("shopee", sh);
        data.put("mercadolivre", Map.of("available", false, "reason", "O Mercado Livre não disponibiliza vendas e comissões de afiliado por API.", "portal", "https://www.mercadolivre.com.br/afiliados/hub"));
        data.put("amazon", Map.of("available", false, "reason", "A Amazon não disponibiliza vendas e comissões de associado por API; veja os relatórios no portal.", "portal", "https://associados.amazon.com.br/home/reports"));
        data.put("updatedAt", Instant.now());
        if (Boolean.TRUE.equals(sh.get("available"))) cache.put(period, new Object[]{System.currentTimeMillis(), data});
        return data;
    }
}
