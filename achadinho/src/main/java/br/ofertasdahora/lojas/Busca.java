package br.ofertasdahora.lojas;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Regra "buscar no marketplace" gravada em Automation.rulesJson.shopeeSearch (nome por compatibilidade):
 * marketplace(s), keyword(s), categoryId, sort(s), limit, minDiscount, keywordCursor (rodízio), windowLimit,
 * shopeeExclude, termFilter. Busca nas lojas, filtra, reordena e grava os produtos.
 */
@Service
public class Busca {
    private static final List<String> SORTS = List.of("TRENDING", "SALES", "COMMISSION", "RELEVANCE", "BOTH", "DEALS", "BUYERS");
    private final Shopee shopee;
    private final MercadoLivre ml;
    private final Amazon amazon;
    private final Ranking ranking;
    private final Db db;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public Busca(Shopee shopee, MercadoLivre ml, Amazon amazon, Ranking ranking, Db db) {
        this.shopee = shopee; this.ml = ml; this.amazon = amazon; this.ranking = ranking; this.db = db;
    }

    // ---------- Leitura da regra ----------

    /** Lista final de termos: `keywords` novo ou `keyword` legado, sem vazios nem repetidos. */
    public static List<String> termos(Map<String, Object> rule) {
        List<String> all = new ArrayList<>();
        for (String k : Texto.listaTexto(rule.get("keywords"))) if (!k.isBlank()) all.add(k.trim());
        String k = Texto.str(rule.get("keyword"));
        if (k != null && !k.isBlank()) all.add(k.trim());
        Map<String, String> vistos = new LinkedHashMap<>();
        for (String t : all) vistos.putIfAbsent(t.toLowerCase(), t);
        return new ArrayList<>(vistos.values());
    }

    public static List<String> sorts(Map<String, Object> rule) {
        LinkedHashSet<String> l = new LinkedHashSet<>();
        for (String s : Texto.listaTexto(rule.get("sorts"))) if (SORTS.contains(s)) l.add(s);
        if (!l.isEmpty()) return new ArrayList<>(l);
        String s = Texto.str(rule.get("sort"));
        return List.of(s != null && SORTS.contains(s) ? s : "TRENDING");
    }

    public static List<String> lojas(Map<String, Object> rule) {
        LinkedHashSet<String> l = new LinkedHashSet<>();
        for (String m : Texto.listaTexto(rule.get("marketplaces"))) if (Lojas.valida(m)) l.add(m);
        if (!l.isEmpty()) return new ArrayList<>(l);
        String m = Texto.str(rule.get("marketplace"));
        return List.of(Lojas.valida(m) ? m : "SHOPEE");
    }

    public static boolean temBusca(Object rules) {
        Map<String, Object> s = Texto.mapa(Texto.mapa(rules).get("shopeeSearch"));
        return !s.isEmpty() && (!termos(s).isEmpty() || s.get("categoryId") != null && !String.valueOf(s.get("categoryId")).isBlank());
    }

    public static int limite(Map<String, Object> rule) { Double d = Texto.positivo(rule.get("limit")); return d == null ? 10 : d.intValue(); }

    public static Integer minDesconto(Map<String, Object> rule) { Double d = Texto.positivo(rule.get("minDiscount")); return d == null ? null : d.intValue(); }

    /**
     * Mínimo de vendidos (pedido do usuário em 2026-11-05). Só a Shopee informa vendas pela API: no Mercado Livre e na
     * Amazon o número não vem, então lá o filtro não se aplica (senão nenhum produto passaria).
     */
    public static Integer minVendidos(Map<String, Object> rule) { Double d = Texto.positivo(rule.get("minSales")); return d == null ? null : d.intValue(); }

    /** Mínimo de vendidos na loja `m`: só a Shopee (ou loja não informada = Shopee) filtra. */
    private static Integer minVendidosNaLoja(Map<String, Object> rule, String m) {
        return m == null || "SHOPEE".equals(m) ? minVendidos(rule) : null;
    }

    private static List<Oferta> filtraVendidos(List<Oferta> l, Integer min) {
        if (min == null) return l;
        return l.stream().filter(o -> o.sales != null && o.sales >= min).toList();
    }

    /** Quantos termos entram por rodada: ~3 produtos por termo, no mínimo 3 termos. */
    public static int tamanhoJanela(int count, int limit) { return Math.min(count, Math.max(3, (int) Math.ceil((limit <= 0 ? 10 : limit) / 3.0))); }

    public record Janela(List<String> terms, int size, int total) {}

    /** Termos desta rodada (rodízio por keywordCursor). */
    public static Janela janela(Map<String, Object> rule) {
        List<String> all = termos(rule);
        Double wl = Texto.positivo(rule.get("windowLimit"));
        int size = tamanhoJanela(all.size(), wl != null ? wl.intValue() : limite(rule));
        if (all.size() <= size) return new Janela(all, size, all.size());
        Double cur = Texto.numero(rule.get("keywordCursor"));
        int round = Math.max(0, cur == null ? 0 : (int) Math.floor(cur));
        int start = (round * size) % all.size();
        List<String> rot = new ArrayList<>(all.subList(start, all.size()));
        rot.addAll(all.subList(0, start));
        return new Janela(rot.subList(0, size), size, all.size());
    }

    /** "Cozinha, Pet Shop e Fitness" ou "categoria 100630", para logs e tela. */
    public static String descreve(Map<String, Object> rule) {
        List<String> ks = termos(rule);
        if (ks.isEmpty()) return "categoria " + rule.get("categoryId");
        if (rule.get("keywordCursor") != null) {
            Janela w = janela(rule);
            if (w.total > w.size) return String.join(", ", w.terms) + " (rodízio: " + w.size + " de " + w.total + " termos)";
        }
        if (ks.size() <= 3) return String.join(", ", ks);
        return String.join(", ", ks.subList(0, 3)) + " +" + (ks.size() - 3);
    }

    public static String nomeLojas(Map<String, Object> rule) { return String.join(" + ", lojas(rule).stream().map(Lojas::nome).toList()); }

    private static Map<String, Object> regraPara(Map<String, Object> rule, String marketplace, int limit) {
        boolean mista = lojas(rule).size() > 1;
        Map<String, Object> r = new HashMap<>(rule);
        r.put("marketplace", marketplace);
        r.remove("marketplaces");
        r.put("limit", limit);
        r.put("windowLimit", rule.get("windowLimit") != null ? rule.get("windowLimit") : rule.get("limit"));
        if (mista) r.remove("categoryId");
        return r;
    }

    // ---------- Combinação ----------

    /** Intercala listas (1º de cada, depois 2º de cada...) sem repetir item, até `limit`. */
    static List<Oferta> intercala(List<List<Oferta>> lists, int limit) {
        Set<String> seen = new HashSet<>();
        List<Oferta> out = new ArrayList<>();
        int longest = 0;
        for (List<Oferta> l : lists) longest = Math.max(longest, l.size());
        for (int i = 0; i < longest && out.size() < limit; i++) for (List<Oferta> l : lists) {
            if (i >= l.size()) continue;
            Oferta o = l.get(i);
            if (seen.add(o.itemId)) { out.add(o); if (out.size() >= limit) break; }
        }
        return out;
    }

    /** Soma pontos pela posição em cada lista (1º vale mais) e devolve os `limit` melhores. */
    static List<Oferta> pontua(List<List<Oferta>> lists, int limit) {
        Map<String, Oferta> ofertas = new LinkedHashMap<>();
        Map<String, Integer> score = new HashMap<>();
        for (List<Oferta> l : lists) for (int i = 0; i < l.size(); i++) {
            Oferta o = l.get(i);
            ofertas.putIfAbsent(o.itemId, o);
            score.merge(o.itemId, l.size() - i, Integer::sum);
        }
        List<Oferta> out = new ArrayList<>(ofertas.values());
        out.sort((a, b) -> score.get(b.itemId) - score.get(a.itemId));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    private <T> List<T> paralelo(List<Callable<T>> tarefas, int max, T vazio) {
        Semaphore s = new Semaphore(max);
        List<Future<T>> fs = new ArrayList<>();
        for (Callable<T> t : tarefas) fs.add(pool.submit(() -> { s.acquire(); try { return t.call(); } catch (Exception e) { return vazio; } finally { s.release(); } }));
        List<T> out = new ArrayList<>();
        for (Future<T> f : fs) { try { out.add(f.get()); } catch (Exception e) { out.add(vazio); } }
        return out;
    }

    private List<Oferta> umaOrdem(String userId, Map<String, Object> rule, String keyword, String sort, int limit, int page) {
        String m = Texto.str(rule.get("marketplace"));
        String cat = rule.get("categoryId") == null ? null : String.valueOf(rule.get("categoryId"));
        if (cat != null && cat.isBlank()) cat = null;
        if ("MERCADO_LIVRE".equals(m)) {
            String s = "RELEVANCE".equals(sort) ? "RELEVANCE" : "TRENDING".equals(sort) ? "TRENDING" : "SALES";
            return ml.busca(userId, keyword, cat, s, limit, page, minDesconto(rule));
        }
        if ("AMAZON".equals(m)) return amazon.busca(keyword, cat, "RELEVANCE".equals(sort) ? "RELEVANCE" : "SALES", limit, page, minDesconto(rule));
        Integer catId = null;
        if (cat != null) { Double d = Texto.numero(cat); if (d != null) catId = d.intValue(); }
        return shopee.buscaMelhores(keyword, catId, sort, limit, page);
    }

    /** Um termo, todos os critérios marcados; um critério que falhar não derruba os outros. */
    private List<Oferta> umTermo(String userId, Map<String, Object> rule, String keyword, int limit, int page) {
        String m = Texto.str(rule.get("marketplace"));
        LinkedHashSet<String> all = new LinkedHashSet<>();
        for (String s : sorts(rule)) {
            if (Ranking.DERIVADOS.contains(s)) all.add(s);
            else if ("AMAZON".equals(m)) all.add("RELEVANCE".equals(s) ? "RELEVANCE" : "SALES");
            else if ("MERCADO_LIVRE".equals(m) && ("COMMISSION".equals(s) || "BOTH".equals(s))) all.add("SALES");
            else all.add(s);
        }
        // "Melhores ofertas da hora" vale sempre, em qualquer loja (pedido do usuário em 2026-11-06): desconto/promoção primeiro.
        all.add("DEALS");
        List<String> derived = all.stream().filter(Ranking.DERIVADOS::contains).toList();
        List<String> sorts = new ArrayList<>(all.stream().filter(s -> !Ranking.DERIVADOS.contains(s)).toList());
        if (sorts.isEmpty()) sorts.add("SALES");
        boolean strict = !Boolean.FALSE.equals(rule.get("termFilter")) && keyword != null && !keyword.isBlank();
        boolean kidOk = FiltroTermo.temaInfantil(termos(rule));
        Set<Integer> exclude = new HashSet<>();
        if (("SHOPEE".equals(m) || m == null)) for (String x : Texto.listaTexto(rule.get("shopeeExclude"))) { Double d = Texto.numero(x); if (d != null) exclude.add(d.intValue()); }
        Integer minSales = minVendidosNaLoja(rule, m);
        // Com filtro de vendidos busca o triplo: muitos itens ficam de fora e a rodada ainda precisa encher.
        int fetchLimit = minSales != null ? Math.min(50, limit * 3) : Math.min(50, limit * 2);
        List<Callable<List<Oferta>>> tarefas = new ArrayList<>();
        for (String s : sorts) tarefas.add(() -> umaOrdem(userId, rule, keyword, s, fetchLimit, page));
        List<List<Oferta>> raw = paralelo(tarefas, 4, List.of());
        if (raw.stream().allMatch(List::isEmpty)) umaOrdem(userId, rule, keyword, sorts.get(0), fetchLimit, page); // devolve o erro real
        List<List<Oferta>> lists = new ArrayList<>();
        for (List<Oferta> l : raw) {
            List<Oferta> inCat = exclude.isEmpty() ? l : l.stream().filter(o -> o.categoryIds == null || o.categoryIds.isEmpty() || !exclude.contains(o.categoryIds.get(0))).toList();
            inCat = filtraVendidos(inCat, minSales);
            // Ofertas da vitrine de afiliados do Mercado Livre não vieram de busca pelo termo: filtro estrito, só passa
            // o que tem a palavra do termo (antes passavam sem filtro e caíam em grupo de outro tema).
            boolean daVitrine = !inCat.isEmpty() && inCat.stream().anyMatch(o -> o.vitrine);
            lists.add(daVitrine ? FiltroTermo.combina(keyword, inCat, kidOk) : strict ? FiltroTermo.filtra(keyword, inCat, kidOk) : inCat);
        }
        if (!derived.isEmpty()) {
            Set<String> seen = new HashSet<>();
            List<Oferta> pool = new ArrayList<>();
            for (List<Oferta> l : lists) for (Oferta o : l) if (seen.add(o.itemId)) pool.add(o);
            for (String d : derived) {
                if ("DEALS".equals(d)) lists.add(Ranking.melhoresOfertas(pool));
                else { try { lists.add(ranking.clientesCompram(userId, pool)); } catch (RuntimeException e) { lists.add(pool); } }
            }
        }
        return comDescontoPrimeiro(pontua(lists, Integer.MAX_VALUE), limit);
    }

    /** Ofertas com desconto/promoção na frente (ordem mantida); sem desconto só completam a lista. */
    static List<Oferta> comDescontoPrimeiro(List<Oferta> l, int limit) {
        List<Oferta> out = new ArrayList<>(l.stream().filter(o -> o.desconto() > 0).toList());
        out.addAll(l.stream().filter(o -> o.desconto() <= 0).toList());
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    private List<Oferta> umaLoja(String userId, Map<String, Object> rule, int limit, int page) {
        List<String> keywords = janela(rule).terms;
        if (keywords.size() <= 1) return umTermo(userId, rule, keywords.isEmpty() ? null : keywords.get(0), limit, page);
        int perTerm = Math.max(3, (int) Math.ceil(limit / (double) keywords.size()));
        List<Callable<List<Oferta>>> tarefas = new ArrayList<>();
        for (String k : keywords) tarefas.add(() -> umTermo(userId, rule, k, perTerm, page));
        List<List<Oferta>> results = paralelo(tarefas, 8, List.of());
        if (results.stream().allMatch(List::isEmpty)) umTermo(userId, rule, keywords.get(0), perTerm, page); // erro real
        Set<String> seen = new HashSet<>();
        List<Oferta> merged = new ArrayList<>();
        for (int i = 0; i < perTerm && merged.size() < limit; i++) for (List<Oferta> l : results) {
            if (i >= l.size()) continue;
            Oferta o = l.get(i);
            if (seen.add(o.itemId)) { merged.add(o); if (merged.size() >= limit) break; }
        }
        return merged;
    }

    /** Busca na(s) loja(s) da regra. Com várias lojas a rodada é dividida e os resultados intercalados. */
    public List<Oferta> busca(String userId, Map<String, Object> rule, int page) {
        int limit = limite(rule);
        List<String> marketplaces = lojas(rule);
        if (marketplaces.size() > 1) {
            int per = Math.max(3, (int) Math.ceil(limit / (double) marketplaces.size()));
            List<Callable<List<Oferta>>> tarefas = new ArrayList<>();
            for (String m : marketplaces) tarefas.add(() -> busca(userId, regraPara(rule, m, per), page));
            List<List<Oferta>> lists = paralelo(tarefas, 3, List.of());
            if (lists.stream().allMatch(List::isEmpty)) busca(userId, regraPara(rule, marketplaces.get(0), per), page);
            return intercala(lists, limit);
        }
        Map<String, Object> r = new HashMap<>(rule);
        r.put("marketplace", marketplaces.get(0));
        r.remove("marketplaces");
        List<Oferta> out = new ArrayList<>();
        for (Oferta o : umaLoja(userId, r, limit, page)) { Oferta c = o.copia(); c.marketplace = marketplaces.get(0); out.add(c); }
        return out;
    }

    // ---------- Gravação ----------

    /** Conta de afiliado do usuário na loja (cria se não existir). */
    public String conta(String userId, String marketplace, String nomeSeNovo) {
        Optional<Map<String, Object>> a = db.um("SELECT id FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND marketplace = :p1", userId, marketplace);
        if (a.isPresent()) return (String) a.get().get("id");
        return db.insere("AffiliateAccount", Map.of("userId", userId, "marketplace", marketplace, "displayName", nomeSeNovo, "createdAt", Instant.now(), "updatedAt", Instant.now()));
    }

    public static Map<String, Object> dadosProduto(Oferta o) {
        List<String> bits = new ArrayList<>();
        if (o.sales != null && o.sales > 0) bits.add(String.format(Locale.ROOT, "%,d", o.sales.longValue()).replace(',', '.') + " vendidos");
        if (o.rating != null && o.rating > 0) bits.add("⭐ " + String.format(Locale.ROOT, "%.1f", o.rating).replace('.', ','));
        if (o.shopName != null) bits.add(o.shopName);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("title", o.title);
        d.put("description", bits.isEmpty() ? null : String.join(" · ", bits));
        d.put("imageUrl", o.imageUrl);
        d.put("productUrl", o.productUrl);
        d.put("affiliateUrl", o.affiliateUrl);
        d.put("price", o.price); d.put("oldPrice", o.oldPrice); d.put("discountPercent", o.discountPercent);
        d.put("commissionRate", o.commissionRate); d.put("commissionValue", o.commissionValue);
        d.put("active", true);
        return d;
    }

    // ---------- Conferência de oferta guardada ----------

    public enum Situacao { DISPONIVEL, INDISPONIVEL, NAO_ACHADA, SEM_CONFIRMAR }

    private static final long NAO_ACHADA_MS = 24 * 3_600_000L;
    /** Produto do Mercado Livre que a busca pelo nome não achou: fica de fora da conferência por 24 h. */
    private final Map<String, Long> naoAchadas = new ConcurrentHashMap<>();

    /** Ficou de fora da conferência (o Mercado Livre não achou pelo nome há menos de 24 h)? */
    public boolean pulada(Map<String, Object> p) {
        Long t = naoAchadas.get(String.valueOf(p.get("id")));
        if (t == null) return false;
        if (System.currentTimeMillis() - t < NAO_ACHADA_MS) return true;
        naoAchadas.remove(String.valueOf(p.get("id")));
        return false;
    }

    /** Resultado da conferência: o produto (com o preço de agora quando DISPONIVEL) e o motivo, para o log. */
    public record Conferencia(Situacao situacao, Map<String, Object> produto, String motivo) { }

    private static final java.util.regex.Pattern SHOPEE_URL = java.util.regex.Pattern.compile("/product/(\\d+)/(\\d+)");

    /**
     * Confere na loja se a oferta guardada ainda existe, antes de reenviar (pedido do usuário em 2026-12-24: quando
     * acabam os produtos novos, saíam ofertas antigas com o preço da última consulta, sem saber se ainda estavam à
     * venda). Shopee: consulta o item pela API. Mercado Livre: a página do produto exige login (manda para
     * "verificação de conta"), então procura o nome na busca do portal de afiliados e acha o mesmo anúncio.
     * Disponível: grava preço, preço antigo e desconto de agora. Indisponível: tira o produto da ativa (uma busca
     * normal que o encontrar de novo o reativa). Sem como conferir (erro, loja sem consulta): SEM_CONFIRMAR.
     */
    public Conferencia confere(Map<String, Object> p) {
        String loja = Texto.str(p.get("marketplace"));
        String ext = Texto.str(p.get("externalId"));
        Optional<Oferta> achada;
        try {
            if ("SHOPEE".equals(loja)) {
                java.util.regex.Matcher m = SHOPEE_URL.matcher(String.valueOf(p.get("productUrl")));
                if (!m.find()) return new Conferencia(Situacao.SEM_CONFIRMAR, p, "endereço da Shopee sem o código do produto");
                achada = shopee.consultaItem(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)));
            } else if ("MERCADO_LIVRE".equals(loja)) {
                if (Texto.vazio(ext)) return new Conferencia(Situacao.SEM_CONFIRMAR, p, "produto sem código do Mercado Livre");
                String nome = nomeParaBusca(Texto.str(p.get("title")));
                achada = ml.afiliado().procura(nome, null).stream().filter(o -> ext.equals(o.itemId)).findFirst();
            } else {
                return new Conferencia(Situacao.SEM_CONFIRMAR, p, Lojas.nome(loja) + " sem consulta de produto");
            }
        } catch (RuntimeException e) {
            return new Conferencia(Situacao.SEM_CONFIRMAR, p, e.getMessage());
        }
        String id = (String) p.get("id");
        if (achada.isEmpty()) {
            if ("MERCADO_LIVRE".equals(loja)) {
                // A busca pelo nome traz ~18 anúncios: perfume com muitos vendedores pode não aparecer e ainda estar à
                // venda (3 de 4 "esgotados" no 1º teste, em 2026-12-24). Não tira da lista: só pula por 24 h.
                naoAchadas.put(id, System.currentTimeMillis());
                return new Conferencia(Situacao.NAO_ACHADA, p, "não apareceu na busca do Mercado Livre pelo nome");
            }
            db.atualiza("Product", id, new HashMap<>(Map.of("active", false, "updatedAt", Instant.now())));
            return new Conferencia(Situacao.INDISPONIVEL, p, "a Shopee não tem mais esse produto em oferta");
        }
        Oferta o = achada.get();
        if (o.price == null) return new Conferencia(Situacao.SEM_CONFIRMAR, p, "a loja não informou o preço");
        Map<String, Object> d = new HashMap<>();
        d.put("price", o.price); d.put("oldPrice", o.oldPrice); d.put("discountPercent", o.discountPercent);
        d.put("active", true); d.put("updatedAt", Instant.now());
        db.atualiza("Product", id, d);
        return new Conferencia(Situacao.DISPONIVEL, db.um("SELECT * FROM \"Product\" WHERE id = :p0", id).orElse(p), "conferido agora");
    }

    /** Primeiras palavras do título (até ~60 letras): o nome inteiro, com 200 letras, atrapalha a busca da loja. */
    static String nomeParaBusca(String titulo) {
        if (titulo == null) return "";
        StringBuilder sb = new StringBuilder();
        // Só letras, números e espaço: um título com "C/3un" fez a busca do portal responder 400 (2026-12-24).
        String limpo = titulo.replaceAll("[^\\p{L}\\p{N}\\s]", " ");
        for (String w : limpo.strip().split("\\s+")) {
            if (sb.length() + w.length() + 1 > 60) break;
            if (sb.length() > 0) sb.append(' ');
            sb.append(w);
        }
        return sb.length() == 0 ? Texto.corta(limpo.strip(), 60) : sb.toString();
    }

    /** Busca e grava/atualiza os produtos do usuário (mesmo externalId atualiza em vez de duplicar). */
    public List<Map<String, Object>> sincroniza(String userId, Map<String, Object> rule, String listId, int page) {
        List<String> marketplaces = lojas(rule);
        if (marketplaces.size() > 1) {
            int limit = limite(rule);
            int per = Math.max(3, (int) Math.ceil(limit / (double) marketplaces.size()));
            List<Callable<List<Map<String, Object>>>> tarefas = new ArrayList<>();
            for (String m : marketplaces) tarefas.add(() -> sincroniza(userId, regraPara(rule, m, per), listId, page));
            List<List<Map<String, Object>>> lists = paralelo(tarefas, 3, List.of());
            if (lists.stream().allMatch(List::isEmpty)) sincroniza(userId, regraPara(rule, marketplaces.get(0), per), listId, page);
            Set<String> seen = new HashSet<>();
            List<Map<String, Object>> out = new ArrayList<>();
            int longest = 0;
            for (List<Map<String, Object>> l : lists) longest = Math.max(longest, l.size());
            for (int i = 0; i < longest && out.size() < limit; i++) for (List<Map<String, Object>> l : lists) {
                if (i < l.size() && seen.add((String) l.get(i).get("id"))) { out.add(l.get(i)); if (out.size() >= limit) break; }
            }
            return out;
        }
        String marketplace = marketplaces.get(0);
        Map<String, Object> r = new HashMap<>(rule);
        r.put("marketplace", marketplace); r.remove("marketplaces");
        List<Oferta> offers = busca(userId, r, page);
        if (offers.isEmpty()) return List.of();
        String accountId = conta(userId, marketplace, "SHOPEE".equals(marketplace) ? "Shopee Affiliate (Open API)" : "AMAZON".equals(marketplace) ? "Amazon Associados" : "Mercado Livre");
        List<Map<String, Object>> products = new ArrayList<>();
        for (Oferta o : offers) {
            Map<String, Object> data = dadosProduto(o);
            data.put("updatedAt", Instant.now());
            Optional<Map<String, Object>> existing = db.um("SELECT id FROM \"Product\" WHERE \"accountId\" = :p0 AND \"externalId\" = :p1", accountId, o.itemId);
            String id;
            if (existing.isPresent()) { id = (String) existing.get().get("id"); db.atualiza("Product", id, data); }
            else { data.put("accountId", accountId); data.put("marketplace", marketplace); data.put("externalId", o.itemId); data.put("createdAt", Instant.now()); id = db.insere("Product", data); }
            if (listId != null) db.executa("INSERT INTO \"ListProduct\" (\"listId\", \"productId\") VALUES (:p0, :p1) ON CONFLICT DO NOTHING", listId, id);
            products.add(db.um("SELECT * FROM \"Product\" WHERE id = :p0", id).orElseThrow());
        }
        return products;
    }
}
