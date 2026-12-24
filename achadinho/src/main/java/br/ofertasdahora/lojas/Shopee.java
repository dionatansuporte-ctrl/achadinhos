package br.ofertasdahora.lojas;

import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.util.Hex;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Cliente da Shopee Affiliate Open API (GraphQL).
 * Endpoint: https://open-api.affiliate.shopee.com.br/graphql
 * Autenticação: header "SHA256 Credential={appId}, Timestamp={ts}, Signature={sha256(appId+ts+payload+secret)}".
 * O offerLink devolvido já é o link de afiliado da conta dona do App ID.
 */
@Service
public class Shopee {
    private static final Logger log = LoggerFactory.getLogger(Shopee.class);
    private static final String ENDPOINT = "https://open-api.affiliate.shopee.com.br/graphql";
    // Enum numérico da API: 1 relevância, 2 mais vendidos, 3 preço desc, 4 preço asc, 5 maior comissão.
    // TRENDING ("mais procurados"): a API não expõe buscas, então usa a ordem de mais vendidos.
    private static final Map<String, Integer> SORT_CODE = Map.of("RELEVANCE", 1, "SALES", 2, "COMMISSION", 5, "TRENDING", 2);
    private static final String QUERY = """
            query Ofertas($keyword: String, $productCatId: Int, $sortType: Int, $page: Int, $limit: Int) {
              productOfferV2(keyword: $keyword, productCatId: $productCatId, sortType: $sortType, page: $page, limit: $limit) {
                nodes {
                  itemId productName imageUrl priceMin priceMax priceDiscountRate
                  commissionRate commission sales ratingStar shopName productLink offerLink productCatIds
                }
                pageInfo { page limit hasNextPage }
              }
            }""";
    /** utmContent chega como "subId1-subId2-..."; o nosso marcador é o que começa com g/c + id do banco. */
    static final Pattern ORIGIN_RE = Pattern.compile("^[gc][a-z0-9]{10,40}$");

    private final Configuracoes cfg;
    private final Map<String, String> linksRastreados = new ConcurrentHashMap<>();

    /** Aviso no WhatsApp quando o link troca para o normal (pedido do usuário em 2026-12-10). */
    private final org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.envio.AvisoZap> aviso;

    public Shopee(Configuracoes cfg, org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.envio.AvisoZap> aviso) { this.cfg = cfg; this.aviso = aviso; }

    public boolean configurada() { return cfg.tem("SHOPEE_APP_ID", "SHOPEE_SECRET"); }

    private Map<String, Object> graphql(String query, Map<String, Object> variaveis) {
        String appId = cfg.get("SHOPEE_APP_ID"), secret = cfg.get("SHOPEE_SECRET");
        if (appId == null || secret == null) throw new IllegalStateException("Shopee não configurada: salve App ID e Secret em Configurações.");
        String payload;
        try { payload = Http.JSON.writeValueAsString(Map.of("query", query, "variables", variaveis)); }
        catch (Exception e) { throw new IllegalStateException(e); }
        long ts = Instant.now().getEpochSecond();
        String assinatura = Hex.sha256(appId + ts + payload + secret);
        Http.Resposta r = Http.postTexto(ENDPOINT, payload, "application/json",
                Map.of("authorization", "SHA256 Credential=" + appId + ", Timestamp=" + ts + ", Signature=" + assinatura));
        Map<String, Object> dados = r.mapa();
        if (!r.ok()) throw new IllegalStateException("Shopee respondeu " + r.status() + ": " + Texto.corta(r.corpo(), 200));
        List<Object> erros = Texto.lista(dados.get("errors"));
        if (!erros.isEmpty()) {
            Map<String, Object> e = Texto.mapa(erros.get(0));
            String m = e.get("message") == null ? "erro desconhecido" : String.valueOf(e.get("message"));
            Object code = Texto.mapa(e.get("extensions")).get("code");
            if ("10020".equals(String.valueOf(code)) || m.toLowerCase().contains("signature")) throw new IllegalStateException("Shopee recusou a assinatura: confira App ID e Secret em Configurações.");
            throw new IllegalStateException("Shopee: " + m);
        }
        return Texto.mapa(dados.get("data"));
    }

    private static Oferta normaliza(Map<String, Object> n) {
        String productUrl = Texto.str(n.get("productLink"));
        if (Texto.vazio(productUrl) || n.get("itemId") == null) return null;
        Oferta o = new Oferta();
        o.itemId = String.valueOf(n.get("itemId"));
        o.title = Texto.corta(n.get("productName") == null ? "Produto Shopee" : String.valueOf(n.get("productName")), 200);
        o.imageUrl = Texto.vazio(Texto.str(n.get("imageUrl"))) ? null : Texto.str(n.get("imageUrl"));
        o.productUrl = productUrl;
        o.affiliateUrl = Texto.vazio(Texto.str(n.get("offerLink"))) ? productUrl : Texto.str(n.get("offerLink"));
        Double price = Texto.numero(n.get("priceMin"));
        Double rate = Texto.numero(n.get("priceDiscountRate"));
        o.price = price;
        if (price != null && rate != null && rate > 0 && rate < 100) {
            o.discountPercent = (int) Math.round(rate);
            o.oldPrice = Texto.duasCasas(price / (1 - rate / 100));
        } else {
            Double max = Texto.numero(n.get("priceMax"));
            if (price != null && max != null && max > price) { o.oldPrice = max; o.discountPercent = (int) Math.round((1 - price / max) * 100); }
        }
        // commissionRate chega como fração ("0.12") em algumas contas e como percentual em outras.
        Double cr = Texto.numero(n.get("commissionRate"));
        if (cr != null) o.commissionRate = cr <= 1 ? Math.round(cr * 10000) / 100.0 : Math.round(cr * 100) / 100.0;
        Double apiCommission = Texto.numero(n.get("commission"));
        if (apiCommission != null && apiCommission > 0) o.commissionValue = Texto.duasCasas(apiCommission);
        else if (price != null && o.commissionRate != null) o.commissionValue = Math.round(price * o.commissionRate) / 100.0;
        o.sales = Texto.numero(n.get("sales"));
        o.rating = Texto.numero(n.get("ratingStar"));
        o.shopName = Texto.vazio(Texto.str(n.get("shopName"))) ? null : Texto.str(n.get("shopName"));
        List<Object> cats = Texto.lista(n.get("productCatIds"));
        if (!cats.isEmpty()) {
            List<Integer> ids = new ArrayList<>();
            for (Object c : cats) { Double d = Texto.numero(c); if (d != null && d > 0) ids.add(d.intValue()); }
            o.categoryIds = ids;
        }
        o.marketplace = "SHOPEE";
        return o;
    }

    /** Busca ofertas por palavra-chave e/ou categoria, ordenadas por vendas ou comissão. */
    public List<Oferta> busca(String keyword, Integer categoryId, String sort, int limit, int page) {
        String k = keyword == null || keyword.isBlank() ? null : keyword.trim();
        if (k == null && categoryId == null) throw new IllegalStateException("Informe uma palavra-chave ou categoria para buscar na Shopee.");
        Map<String, Object> v = new HashMap<>();
        v.put("keyword", k);
        v.put("productCatId", categoryId);
        v.put("sortType", SORT_CODE.getOrDefault(sort == null ? "SALES" : sort, 2));
        v.put("page", Math.max(page, 1));
        v.put("limit", Math.min(Math.max(limit, 1), 50));
        Map<String, Object> d = graphql(QUERY, v);
        List<Oferta> out = new ArrayList<>();
        for (Object n : Texto.lista(Texto.mapa(d.get("productOfferV2")).get("nodes"))) {
            Oferta o = normaliza(Texto.mapa(n));
            if (o != null) out.add(o);
        }
        return out;
    }

    private static final String QUERY_ITEM = """
            query Item($itemId: Int64, $shopId: Int64) {
              productOfferV2(itemId: $itemId, shopId: $shopId, limit: 1) {
                nodes {
                  itemId productName imageUrl priceMin priceMax priceDiscountRate
                  commissionRate commission sales ratingStar shopName productLink offerLink productCatIds
                }
              }
            }""";

    /**
     * Consulta um produto só (conferir oferta guardada antes de reenviar, pedido do usuário em 2026-12-24).
     * Vazio = a Shopee não tem mais esse produto em oferta (esgotado, removido ou fora do programa de afiliados).
     * Falha de rede/credencial sobe como exceção (não dá para concluir nada).
     */
    public Optional<Oferta> consultaItem(long shopId, long itemId) {
        Map<String, Object> v = new HashMap<>();
        v.put("itemId", itemId);
        v.put("shopId", shopId);
        Map<String, Object> d = graphql(QUERY_ITEM, v);
        for (Object n : Texto.lista(Texto.mapa(d.get("productOfferV2")).get("nodes"))) {
            Oferta o = normaliza(Texto.mapa(n));
            if (o != null && String.valueOf(itemId).equals(o.itemId)) return Optional.of(o);
        }
        return Optional.empty();
    }

    /** "Mais vendidos" e "maior comissão" numa lista só (BOTH): junta sem repetir e prioriza quem aparece nas duas. */
    public List<Oferta> buscaMelhores(String keyword, Integer categoryId, String sort, int limit, int page) {
        int lim = limit <= 0 ? 10 : limit;
        if (sort != null && !"BOTH".equals(sort)) return busca(keyword, categoryId, sort, lim, page);
        List<Oferta> porVendas = busca(keyword, categoryId, "SALES", lim, page);
        List<Oferta> porComissao = busca(keyword, categoryId, "COMMISSION", lim, page);
        return Busca.pontua(List.of(porVendas, porComissao), lim);
    }

    // ---------- Relatório de conversões (vendas e comissões da conta) ----------

    public static class Venda {
        public String conversionId, orderId, status, itemId, itemName, imageUrl, origin;
        public Instant purchaseTime;
        public int qty;
        public Double itemPrice;
        public double commission;
    }

    private static String consultaConversoes(boolean comScroll, boolean comUtm) {
        return "query Conversoes($start: Int64, $end: Int64, $limit: Int" + (comScroll ? ", $scrollId: String" : "") + ") {\n"
                + "  conversionReport(purchaseTimeStart: $start, purchaseTimeEnd: $end, limit: $limit" + (comScroll ? ", scrollId: $scrollId" : "") + ") {\n"
                + "    nodes {\n      conversionId purchaseTime totalCommission" + (comUtm ? " utmContent" : "") + "\n"
                + "      orders { orderId orderStatus items { itemId itemName itemPrice qty imageUrl itemTotalCommission displayItemStatus } }\n"
                + "    }\n    pageInfo { hasNextPage scrollId }\n  }\n}";
    }

    private static String normStatus(Object s) {
        String t = String.valueOf(s == null ? "" : s).toUpperCase();
        if (t.contains("COMPLET")) return "COMPLETED";
        if (t.contains("CANCEL")) return "CANCELLED";
        if (t.contains("UNPAID")) return "UNPAID";
        if (t.contains("PEND")) return "PENDING";
        return "OTHER";
    }

    private static String origem(Object utm) {
        for (String x : String.valueOf(utm == null ? "" : utm).split("-")) if (ORIGIN_RE.matcher(x.trim()).matches()) return x.trim();
        return null;
    }

    /** Todas as vendas atribuídas à conta no período (pagina até acabar; o scrollId vale 30 s). */
    public List<Venda> vendas(Instant inicio, Instant fim) {
        List<Venda> out = new ArrayList<>();
        String scrollId = null;
        boolean comUtm = true;
        for (int pagina = 0; pagina < 40; pagina++) {
            Map<String, Object> vars = new HashMap<>();
            // Int64 nesta API só aceita como string no JSON de variáveis.
            vars.put("start", String.valueOf(inicio.getEpochSecond()));
            vars.put("end", String.valueOf(fim.getEpochSecond()));
            vars.put("limit", 100);
            if (scrollId != null) vars.put("scrollId", scrollId);
            Map<String, Object> dados;
            try {
                dados = graphql(consultaConversoes(scrollId != null, comUtm), vars);
            } catch (IllegalStateException e) {
                // Conta sem o campo utmContent: segue sem saber a origem em vez de perder o relatório inteiro.
                if (!comUtm || !e.getMessage().toLowerCase().contains("utmcontent")) throw e;
                comUtm = false;
                dados = graphql(consultaConversoes(scrollId != null, false), vars);
            }
            Map<String, Object> rep = Texto.mapa(dados.get("conversionReport"));
            for (Object no : Texto.lista(rep.get("nodes"))) {
                Map<String, Object> n = Texto.mapa(no);
                Double pt = Texto.numero(n.get("purchaseTime"));
                Instant quando = Instant.ofEpochSecond(pt == null ? 0 : pt.longValue());
                String origin = origem(n.get("utmContent"));
                for (Object po : Texto.lista(n.get("orders"))) {
                    Map<String, Object> o = Texto.mapa(po);
                    for (Object ii : Texto.lista(o.get("items"))) {
                        Map<String, Object> it = Texto.mapa(ii);
                        Venda v = new Venda();
                        v.conversionId = String.valueOf(n.get("conversionId"));
                        v.orderId = o.get("orderId") == null ? "" : String.valueOf(o.get("orderId"));
                        v.purchaseTime = quando;
                        v.status = normStatus(it.get("displayItemStatus") != null ? it.get("displayItemStatus") : o.get("orderStatus"));
                        v.itemId = it.get("itemId") == null ? "" : String.valueOf(it.get("itemId"));
                        v.itemName = it.get("itemName") == null ? "Produto" : String.valueOf(it.get("itemName"));
                        v.imageUrl = Texto.vazio(Texto.str(it.get("imageUrl"))) ? null : Texto.str(it.get("imageUrl"));
                        Double q = Texto.numero(it.get("qty"));
                        v.qty = q == null || q <= 0 ? 1 : q.intValue();
                        v.itemPrice = Texto.numero(it.get("itemPrice"));
                        Double c = Texto.numero(it.get("itemTotalCommission"));
                        v.commission = c == null ? 0 : c;
                        v.origin = origin;
                        out.add(v);
                    }
                }
            }
            Map<String, Object> pi = Texto.mapa(rep.get("pageInfo"));
            if (!Boolean.TRUE.equals(pi.get("hasNextPage")) || Texto.vazio(Texto.str(pi.get("scrollId")))) break;
            scrollId = String.valueOf(pi.get("scrollId"));
        }
        return out;
    }

    /** Qualquer URL da Shopee (cupons, categoria, loja...) em link curto de afiliado (s.shopee.com.br/...). */
    public String linkCurto(String originUrl, List<String> subIds) {
        String mutation = "mutation Curto($originUrl: String!, $subIds: [String!]) {\n  generateShortLink(input: { originUrl: $originUrl, subIds: $subIds }) { shortLink }\n}";
        Map<String, Object> d = graphql(mutation, Map.of("originUrl", originUrl, "subIds", subIds == null ? List.of() : subIds));
        String link = Texto.str(Texto.mapa(d.get("generateShortLink")).get("shortLink"));
        if (Texto.vazio(link)) throw new IllegalStateException("Shopee não devolveu o link curto.");
        return link;
    }

    /**
     * Link de afiliado marcado com a origem (subId "g<canal>" ou "c<cliente>") para o relatório de vendas.
     * Falhou? Devolve null e quem chamou manda o link de sempre.
     */
    public String linkRastreado(String productUrl, String origin) {
        if (productUrl == null || !productUrl.toLowerCase().contains("shopee.com.br") || origin == null || !ORIGIN_RE.matcher(origin).matches()) return null;
        String chave = productUrl + "|" + origin;
        String hit = linksRastreados.get(chave);
        if (hit != null) return hit;
        try {
            String link = linkCurto(productUrl, List.of(origin));
            if (linksRastreados.size() > 2000) linksRastreados.clear();
            linksRastreados.put(chave, link);
            return link;
        } catch (RuntimeException e) {
            log.error("[shopee] link com origem {} falhou, vai o link normal: {}", origin, e.getMessage());
            // Uma vez por hora no máximo: se a Shopee ficar fora, cada envio falharia aqui.
            try {
                br.ofertasdahora.envio.AvisoZap z = aviso.getIfAvailable();
                if (z != null) z.unico("shopee-link", java.time.Duration.ofHours(1), "🔗 *Shopee: troca de link*\n\nNão consegui gerar o link da Shopee marcado com o grupo, então a oferta foi com o link de afiliado normal (a comissão continua, só a tela Vendas não mostra de qual grupo veio).\n\n_Motivo: " + Texto.corta(String.valueOf(e.getMessage()), 220) + "_\n\nSe repetir muito, confira o App ID e o Secret da Shopee em Configurações. 😉");
            } catch (RuntimeException ignorado) { }
            return null;
        }
    }
}
