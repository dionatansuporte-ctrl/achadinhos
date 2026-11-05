package br.ofertasdahora.lojas;

import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Amazon (Programa de Associados da Amazon.com.br).
 * Link de afiliado: qualquer link com `tag=SUA-TAG-20` paga a comissão; funciona sem API.
 * Busca: Creators API (credenciais em Associates Central → Ferramentas → Creators API); a Amazon só libera
 * depois de vendas qualificadas recentes. Token client_credentials vale ~1 h; até 10 itens por chamada.
 */
@Service
public class Amazon {
    private static final String TOKEN_URL = "https://api.amazon.com/auth/o2/token";
    private static final String API = "https://creatorsapi.amazon/catalog/v1";
    private static final String MARKETPLACE = "www.amazon.com.br";
    private static final String SITE = "https://www.amazon.com.br";
    private static final List<String> RESOURCES = List.of("itemInfo.title", "images.primary.large", "offersV2.listings.price", "offersV2.listings.merchantInfo");
    private static final Pattern ASIN = Pattern.compile("(?:/dp/|/gp/product/|/gp/aw/d/|/product/|/exec/obidos/asin/)([A-Z0-9]{10})(?=[/?#&]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_AMAZON = Pattern.compile("(^|//|\\.)(amazon\\.com\\.br|amazon\\.com|amzn\\.to|amzn\\.com|a\\.co)(/|$|\\?)", Pattern.CASE_INSENSITIVE);

    private final Configuracoes cfg;
    private volatile String tokenChave, token;
    private volatile long tokenAte;

    public Amazon(Configuracoes cfg) { this.cfg = cfg; }

    public static String extraiAsin(String url) {
        Matcher m = ASIN.matcher(url == null ? "" : url);
        return m.find() ? m.group(1).toUpperCase() : null;
    }

    /** Domínios aceitos como Amazon: o próprio domínio ou um subdomínio dele (conferido no host, não no texto do link). */
    private static final List<String> DOMINIOS = List.of("amazon.com.br", "amazon.com", "amzn.to", "amzn.com", "a.co");

    private static boolean hostAmazon(String url) {
        try {
            URI u = URI.create(url.trim());
            String sch = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            String h = u.getHost() == null ? "" : u.getHost().toLowerCase();
            return (sch.equals("http") || sch.equals("https")) && DOMINIOS.stream().anyMatch(d -> h.equals(d) || h.endsWith("." + d));
        } catch (RuntimeException e) { return false; }
    }

    public static boolean ehAmazon(String url) { return url != null && hostAmazon(url); }

    /** Link curto (amzn.to, a.co) → link completo, seguindo os redirecionamentos (cada salto só para a Amazon). */
    public static String expande(String url) {
        if (url == null || !hostAmazon(url) || !Pattern.compile("amzn\\.to|a\\.co/|amzn\\.com", Pattern.CASE_INSENSITIVE).matcher(url).find()) return url;
        String atual = url;
        for (int i = 0; i < 5; i++) {
            if (!hostAmazon(atual)) break; // redirecionou para fora da Amazon: não segue
            try { br.ofertasdahora.whatsapp.Midia.exigePublico(atual); } catch (IllegalArgumentException e) { break; }
            Http.Resposta r;
            try { r = Http.getSemRedirect(atual, Map.of("user-agent", "Mozilla/5.0", "accept", "text/html")); }
            catch (RuntimeException e) { break; }
            String next = r.cabecalho("location");
            if (next == null) break;
            String prox = URI.create(atual).resolve(next).toString();
            if (!hostAmazon(prox)) break; // não leva a outro site
            atual = prox;
            if (atual.toLowerCase().contains("amazon.com") && extraiAsin(atual) != null) break;
        }
        return atual;
    }

    public static String normalizaTag(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        Matcher m = Pattern.compile("[?&]tag=([^&#\\s]+)", Pattern.CASE_INSENSITIVE).matcher(s);
        if (m.find()) return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
        return s.replaceFirst("(?i)^tag=", "");
    }

    /** Tag salva pelo usuário ("" se não tiver). */
    public String tag() { return normalizaTag(cfg.get("AMAZON_PARTNER_TAG")); }

    /** Com ASIN vira amazon.com.br/dp/ASIN?tag=..., sem o rastreio de outro afiliado; sem ASIN só troca a tag. */
    public static String linkAfiliado(String url, String tag) {
        String asin = extraiAsin(url);
        if (asin != null) return tag == null || tag.isEmpty() ? SITE + "/dp/" + asin : SITE + "/dp/" + asin + "?tag=" + URLEncoder.encode(tag, StandardCharsets.UTF_8);
        if (tag == null || tag.isEmpty()) return url;
        try {
            URI u = URI.create(url);
            Map<String, String> params = new LinkedHashMap<>();
            if (u.getRawQuery() != null) for (String p : u.getRawQuery().split("&")) if (!p.isEmpty()) {
                String[] kv = p.split("=", 2);
                params.put(kv[0], kv.length > 1 ? kv[1] : "");
            }
            for (String k : List.of("tag", "ascsubtag", "linkCode", "linkId", "ref_", "camp", "creative")) params.remove(k);
            params.put("tag", URLEncoder.encode(tag, StandardCharsets.UTF_8));
            StringBuilder q = new StringBuilder();
            params.forEach((k, v) -> { if (q.length() > 0) q.append('&'); q.append(k).append('=').append(v); });
            String base = url.split("\\?", 2)[0].split("#", 2)[0];
            return base + "?" + q;
        } catch (Exception e) { return url; }
    }

    private String accessToken(String id, String secret) {
        String chave = id + ":" + secret.substring(Math.max(0, secret.length() - 6));
        if (token != null && chave.equals(tokenChave) && tokenAte > System.currentTimeMillis()) return token;
        Http.Resposta r = Http.postJson(TOKEN_URL, Map.of("grant_type", "client_credentials", "client_id", id, "client_secret", secret, "scope", "creatorsapi::default"), Map.of("accept", "application/json"));
        Map<String, Object> d = r.mapa();
        if (!r.ok() || d.get("access_token") == null) {
            Object why = d.get("error_description") != null ? d.get("error_description") : d.get("error") != null ? d.get("error") : "HTTP " + r.status();
            throw new IllegalStateException("Amazon recusou as credenciais da Creators API (" + why + "). Confira o Credential ID e o Secret em Configurações.");
        }
        Double exp = Texto.numero(d.get("expires_in"));
        tokenChave = chave;
        token = String.valueOf(d.get("access_token"));
        tokenAte = System.currentTimeMillis() + Math.max(60, (exp == null ? 3600 : exp.longValue()) - 120) * 1000;
        return token;
    }

    private Map<String, Object> chama(String operacao, Map<String, Object> corpo) {
        String id = cfg.get("AMAZON_CREDENTIAL_ID"), secret = cfg.get("AMAZON_CREDENTIAL_SECRET"), tag = tag();
        if (tag.isEmpty()) throw new IllegalStateException("Amazon não configurada: salve sua tag de associado (ex.: seunome-20) em Configurações.");
        if (id == null || secret == null) throw new IllegalStateException("Busca na Amazon precisa das credenciais da Creators API (Associates Central → Ferramentas → Creators API). Sem elas, cole os links da Amazon em Capturar ofertas.");
        String t = accessToken(id, secret);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("partnerTag", tag); body.put("marketplace", MARKETPLACE); body.put("resources", RESOURCES);
        body.putAll(corpo);
        Http.Resposta r = Http.postJson(API + "/" + operacao, body, Map.of("authorization", "Bearer " + t, "accept", "application/json", "x-marketplace", MARKETPLACE));
        Map<String, Object> d = r.mapa();
        if (r.status() == 401) token = null;
        if (!r.ok()) {
            List<Object> errs = Texto.lista(d.get("errors"));
            Object msg = !errs.isEmpty() ? Texto.mapa(errs.get(0)).get("message") : d.get("message") != null ? d.get("message") : d.get("error") != null ? d.get("error") : "HTTP " + r.status();
            if (r.status() == 401 || r.status() == 403) throw new IllegalStateException("Amazon negou o acesso à Creators API (" + msg + "). A Amazon só libera a busca depois de vendas recentes pelo seu link; até lá, use Capturar ofertas com links da Amazon.");
            if (r.status() == 429) throw new IllegalStateException("Amazon: muitas buscas seguidas (limite da Creators API). Tente de novo em alguns minutos.");
            throw new IllegalStateException("Falha na busca da Amazon: " + Texto.corta(String.valueOf(msg), 200));
        }
        return d;
    }

    private static Oferta normaliza(Map<String, Object> item, String tag) {
        String asin = Texto.str(item.get("asin"));
        String title = Texto.str(Texto.mapa(Texto.mapa(item.get("itemInfo")).get("title")).get("displayValue"));
        if (Texto.vazio(asin) || Texto.vazio(title)) return null;
        List<Object> listings = Texto.lista(Texto.mapa(item.get("offersV2")).get("listings"));
        Map<String, Object> listing = listings.isEmpty() ? Map.of() : Texto.mapa(listings.get(0));
        Map<String, Object> preco = Texto.mapa(listing.get("price"));
        Double price = Texto.positivo(Texto.mapa(preco.get("money")).get("amount"));
        Double basis = Texto.positivo(Texto.mapa(Texto.mapa(preco.get("savingBasis")).get("money")).get("amount"));
        Double old = basis != null && price != null && basis > price ? basis : null;
        Double pct = Texto.positivo(Texto.mapa(preco.get("savings")).get("percentage"));
        if (pct == null && old != null && price != null) pct = (double) Math.round((1 - price / old) * 100);
        Oferta o = new Oferta();
        o.itemId = asin; o.title = title;
        Map<String, Object> primary = Texto.mapa(Texto.mapa(item.get("images")).get("primary"));
        o.imageUrl = Texto.str(Texto.mapa(primary.get("large")).get("url"));
        if (o.imageUrl == null) o.imageUrl = Texto.str(Texto.mapa(primary.get("medium")).get("url"));
        o.price = price; o.oldPrice = old; o.discountPercent = pct == null ? null : (int) Math.round(pct);
        o.shopName = Texto.str(Texto.mapa(listing.get("merchantInfo")).get("name"));
        String productUrl = item.get("detailPageURL") != null ? String.valueOf(item.get("detailPageURL")) : SITE + "/dp/" + asin;
        o.productUrl = SITE + "/dp/" + asin;
        o.affiliateUrl = linkAfiliado(productUrl, tag);
        o.marketplace = "AMAZON";
        return o;
    }

    /** Busca por palavra-chave. Pede de 10 em 10 (limite da Amazon) até completar `limit`. */
    public List<Oferta> busca(String keyword, String searchIndex, String sort, int limit, int page, Integer minDiscount) {
        if (keyword == null || keyword.isBlank()) throw new IllegalStateException("A busca da Amazon precisa de uma palavra-chave.");
        String tag = tag();
        int lim = Math.max(1, Math.min(limit <= 0 ? 10 : limit, 30));
        int paginas = (int) Math.ceil(lim / 10.0);
        int primeira = (Math.max(page, 1) - 1) * paginas + 1;
        List<Oferta> out = new ArrayList<>();
        Set<String> vistos = new HashSet<>();
        for (int p = primeira; p < primeira + paginas && p <= 10 && out.size() < lim; p++) {
            Map<String, Object> corpo = new LinkedHashMap<>();
            corpo.put("keywords", keyword.trim());
            corpo.put("searchIndex", searchIndex == null || searchIndex.isBlank() ? "All" : searchIndex);
            corpo.put("itemCount", 10);
            corpo.put("itemPage", p);
            corpo.put("sortBy", "RELEVANCE".equals(sort) ? "Relevance" : "Featured");
            if (minDiscount != null && minDiscount > 0) corpo.put("minSavingPercent", Math.min(99, Math.max(1, minDiscount)));
            Map<String, Object> d = chama("searchItems", corpo);
            List<Object> items = Texto.lista(Texto.mapa(d.get("searchResult")).get("items"));
            for (Object it : items) {
                Oferta o = normaliza(Texto.mapa(it), tag);
                if (o != null && vistos.add(o.itemId)) out.add(o);
            }
            if (items.size() < 10) break;
        }
        return out.size() > lim ? new ArrayList<>(out.subList(0, lim)) : out;
    }

    /** Um produto pelo ASIN (cadastro por link). Sem credenciais da API, devolve null. */
    public Oferta item(String asin) {
        if (cfg.get("AMAZON_CREDENTIAL_ID") == null || cfg.get("AMAZON_CREDENTIAL_SECRET") == null) return null;
        Map<String, Object> d = chama("getItems", Map.of("itemIds", List.of(asin), "itemIdType", "ASIN"));
        List<Object> items = Texto.lista(Texto.mapa(d.get("itemsResult")).get("items"));
        return items.isEmpty() ? null : normaliza(Texto.mapa(items.get(0)), tag());
    }
}
