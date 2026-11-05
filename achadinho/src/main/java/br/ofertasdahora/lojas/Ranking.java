package br.ofertasdahora.lojas;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Critérios que não existem nas APIs das lojas: o robô busca normalmente e reordena aqui.
 * DEALS ("Melhores ofertas da hora"): maior desconto pesando vendas e nota.
 * BUYERS ("O que meus clientes compram"): parecido com o que já foi comprado pelos seus links (Shopee, 30 dias)
 * e com o que os clientes pediram no WhatsApp.
 */
@Service
public class Ranking {
    public static final List<String> DERIVADOS = List.of("DEALS", "BUYERS");
    private static final Set<String> STOP = Set.of("de", "do", "da", "dos", "das", "com", "para", "pra", "por", "sem", "em", "no", "na", "um", "uma", "kit", "novo", "nova", "original", "promocao", "oferta", "envio", "frete", "gratis", "unidade", "unidades", "pcs", "pecas", "peca", "cor", "tamanho", "the", "and", "quero", "cupom", "numero", "olha", "encontrei", "achei", "tem", "voce", "algum", "alguma", "preciso", "procuro", "busca", "buscar");
    private static final long INTERESSE_TTL = 30 * 60_000;

    private record Interesse(long em, Set<String> itens, Map<String, Integer> palavras) {}
    private final Map<String, Interesse> cache = new ConcurrentHashMap<>();
    private final Shopee shopee;
    private final Db db;

    public Ranking(Shopee shopee, Db db) {
        this.shopee = shopee;
        this.db = db;
    }

    private static List<String> tokens(String text) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String w : Texto.palavras(text)) if (w.length() >= 3 && !STOP.contains(w) && !w.matches("\\d+")) out.add(w);
        return new ArrayList<>(out);
    }

    /** Desconto vale mais quando o produto já vende bem e tem nota boa. */
    public static List<Oferta> melhoresOfertas(List<Oferta> pool) {
        List<Oferta> out = new ArrayList<>(pool);
        Map<Oferta, Double> s = new IdentityHashMap<>();
        for (Oferta o : pool) s.put(o, o.desconto() * Math.log10((o.sales == null ? 0 : o.sales) + 10) * (o.rating != null ? Math.min(1, o.rating / 5) : 0.9));
        out.sort((a, b) -> Double.compare(s.get(b), s.get(a))); // estável
        return out;
    }

    private Interesse interesse(String userId) {
        Interesse c = cache.get(userId);
        if (c != null && System.currentTimeMillis() - c.em < INTERESSE_TTL) return c;
        Instant desde = Instant.now().minusSeconds(30L * 86_400);
        Set<String> itens = new HashSet<>();
        Map<String, Integer> palavras = new HashMap<>();
        try {
            for (Shopee.Venda v : shopee.vendas(desde, Instant.now())) {
                if ("CANCELLED".equals(v.status)) continue;
                itens.add(v.itemId);
                for (String t : tokens(v.itemName)) palavras.merge(t, 3 * Math.max(1, v.qty), Integer::sum);
            }
        } catch (RuntimeException ignorado) { /* Shopee fora: segue só com os pedidos */ }
        try {
            for (Map<String, Object> r : db.lista("""
                    SELECT r.keyword FROM "CustomerRequest" r JOIN "Customer" c ON c.id = r."customerId"
                    WHERE r."createdAt" >= :p0 AND r.keyword IS NOT NULL AND c."userId" = :p1 ORDER BY r."createdAt" DESC LIMIT 2000""", desde, userId)) {
                for (String t : tokens((String) r.get("keyword"))) palavras.merge(t, 1, Integer::sum);
            }
        } catch (RuntimeException ignorado) { }
        Interesse i = new Interesse(System.currentTimeMillis(), itens, palavras);
        cache.put(userId, i);
        return i;
    }

    /** Produto já vendido pelos seus links vai na frente; depois, quem tem mais palavras do que os clientes compram/pedem. */
    public List<Oferta> clientesCompram(String userId, List<Oferta> pool) {
        Interesse i = interesse(userId);
        if (i.itens.isEmpty() && i.palavras.isEmpty()) return pool;
        List<Oferta> out = new ArrayList<>(pool);
        Map<Oferta, Integer> s = new IdentityHashMap<>();
        for (Oferta o : pool) {
            int pts = i.itens.contains(o.itemId) ? 1000 : 0;
            for (String t : tokens(o.title)) pts += i.palavras.getOrDefault(t, 0);
            s.put(o, pts);
        }
        out.sort((a, b) -> s.get(b) - s.get(a));
        return out;
    }
}
