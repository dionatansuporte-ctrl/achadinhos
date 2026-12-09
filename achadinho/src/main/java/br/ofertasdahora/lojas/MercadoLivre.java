package br.ofertasdahora.lojas;

import br.ofertasdahora.auth.Cripto;
import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mercado Livre: OAuth da conta, busca de ofertas e importação por link.
 *
 * Desde 2025 o ML devolve 403 em /sites/MLB/search e /items/{id} para apps de afiliado. O que segue aberto:
 *   /sites/MLB/domain_discovery/search (palavra-chave -> categorias), /highlights/MLB/category/X (mais vendidos),
 *   /products/{id}, /products/{id}/items, /products/search (catálogo por texto) e /trends/MLB (mais buscados).
 * A busca por palavra descobre as categorias e pega os mais vendidos delas; cada oferta = produto de catálogo +
 * anúncio mais barato. Não há comissão por API; o link de afiliado é o oficial do gerador do portal quando a
 * sessão de afiliado está cadastrada e válida (ver MlAfiliado); senão, a URL com o ML_AFFILIATE_SUFFIX do usuário.
 */
@Service
public class MercadoLivre {
    private static final String API = "https://api.mercadolibre.com";
    private static final String AUTH = "https://auth.mercadolivre.com.br/authorization";
    private static final String TOKEN = "https://api.mercadolibre.com/oauth/token";
    // Página pública (GitHub Pages) que repassa ?code&state para a API local: aceita pelo DevCenter por ser HTTPS público.
    public static final String REDIRECT_PADRAO = DotEnv.get("ML_REDIRECT_DEFAULT", "https://dionatansuporte-ctrl.github.io/boot-link/ml-callback.html");
    private static final int MAX_CATEGORIAS_POR_TERMO = 3;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Configuracoes cfg;
    private final Db db;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    // O refresh_token do ML vale uma vez só: várias buscas em paralelo não podem renovar ao mesmo tempo.
    private final ConcurrentHashMap<String, Object> travas = new ConcurrentHashMap<>();
    // Desde ~23/11/2026 o ML responde 403 (PolicyAgent) em /products/{id}/items, a única fonte de preço. Sem preço
    // não há oferta (o usuário quer preço e desconto na mensagem): a busca avisa com erro claro em vez de devolver
    // "0 produtos", e por 1 h nem chama a API (centenas de chamadas inúteis por hora viravam 429).
    private static final long PRECO_BLOQUEADO_MS = 3_600_000L;
    private static final String PRECO_BLOQUEADO = "O Mercado Livre bloqueou a consulta de preço para este aplicativo (403), então não dá para montar ofertas com preço e desconto. A conta está conectada; o bloqueio é do lado do Mercado Livre.";
    private volatile long precoBloqueadoEm = 0;

    private final MlAfiliado afiliado;

    public MercadoLivre(Configuracoes cfg, Db db, MlAfiliado afiliado) {
        this.cfg = cfg;
        this.db = db;
        this.afiliado = afiliado;
    }

    /** Sessão de afiliado (cookies + etiqueta) e gerador oficial de links. */
    public MlAfiliado afiliado() { return afiliado; }

    /** Sessão de afiliado (cookies + etiqueta) cadastrada: o Mercado Livre funciona só por ela, sem App ID/Secret. */
    public boolean soSessao() {
        try { return afiliado.cadastrada(); } catch (RuntimeException e) { return false; }
    }

    /**
     * Link de afiliado de uma URL do Mercado Livre: o oficial do gerador do portal quando a sessão está válida;
     * senão a URL com o ML_AFFILIATE_SUFFIX, como sempre foi.
     */
    public String linkAfiliado(String url) {
        String oficial = afiliado.link(url);
        return oficial != null ? oficial : aplicaSufixo(url, cfg.get("ML_AFFILIATE_SUFFIX"));
    }

    // ---------- OAuth ----------

    /** URL de retorno: túnel (apps/api/ml-redirect.txt) > Configurações > página pública. */
    public String redirectUri() {
        try {
            Path f = DotEnv.raiz().resolve("../apps/api/ml-redirect.txt").normalize();
            if (Files.isRegularFile(f)) {
                String v = Files.readString(f).trim();
                if (v.matches("^https://\\S+/api/integrations/mercadolivre/callback$")) return v;
            }
        } catch (Exception ignorado) { /* sem túnel */ }
        String s = cfg.get("ML_REDIRECT_URI");
        return s != null ? s : REDIRECT_PADRAO;
    }

    public record Pkce(String verifier, String challenge) {}

    public static Pkce pkce() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return new Pkce(verifier, Base64.getUrlEncoder().withoutPadding().encodeToString(h));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public String urlAutorizacao(String state, String challenge) {
        String q = "response_type=code&client_id=" + enc(cfg.get("ML_CLIENT_ID") == null ? "" : cfg.get("ML_CLIENT_ID"))
                + "&redirect_uri=" + enc(redirectUri()) + "&state=" + enc(state);
        if (challenge != null) q += "&code_challenge=" + enc(challenge) + "&code_challenge_method=S256";
        return AUTH + "?" + q;
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private Map<String, Object> tokenRequest(Map<String, String> campos, String erroPadrao) {
        Map<String, String> c = new LinkedHashMap<>(campos);
        c.put("client_id", cfg.get("ML_CLIENT_ID") == null ? "" : cfg.get("ML_CLIENT_ID"));
        c.put("client_secret", cfg.get("ML_CLIENT_SECRET") == null ? "" : cfg.get("ML_CLIENT_SECRET"));
        Http.Resposta r = Http.postForm(TOKEN, c, Map.of("accept", "application/json"));
        Map<String, Object> d = r.mapa();
        if (!r.ok()) {
            // App ID/Secret recusados (Secret trocado ou app desativado no portal do ML): reconectar não resolve.
            if ("invalid_client".equals(d.get("error")))
                throw new IllegalStateException("o Mercado Livre recusou o App ID e o Secret salvos (Secret renovado ou aplicativo desativado em developers.mercadolivre.com.br). "
                        + "Copie o Secret atual do aplicativo, cole em Configurações > Mercado Livre, salve e clique em Conectar");
            Object m = d.get("message") != null ? d.get("message") : d.get("error");
            throw new IllegalStateException(m == null ? erroPadrao : String.valueOf(m));
        }
        return d;
    }

    public Map<String, Object> trocaCodigo(String code, String verifier) {
        Map<String, String> c = new LinkedHashMap<>(Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", redirectUri()));
        if (verifier != null) c.put("code_verifier", verifier);
        return tokenRequest(c, "Falha ao trocar código do Mercado Livre.");
    }

    public Map<String, Object> renovaToken(String refreshToken) {
        return tokenRequest(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken), "Falha ao renovar token do Mercado Livre.");
    }

    /** Grava os tokens (criptografados) na conta do usuário. */
    public void salvaTokens(String userId, Map<String, Object> t) {
        Double exp = Texto.numero(t.get("expires_in"));
        Instant venc = Instant.now().plusSeconds(exp == null ? 21600 : exp.longValue());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("accessToken", Cripto.cifra(String.valueOf(t.get("access_token"))));
        d.put("refreshToken", t.get("refresh_token") == null ? null : Cripto.cifra(String.valueOf(t.get("refresh_token"))));
        d.put("expiresAt", venc);
        d.put("externalUserId", t.get("user_id") == null ? null : String.valueOf(t.get("user_id")));
        d.put("updatedAt", Instant.now());
        Optional<Map<String, Object>> conta = db.um("SELECT id FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND marketplace = 'MERCADO_LIVRE'", userId);
        if (conta.isPresent()) db.atualiza("AffiliateAccount", (String) conta.get().get("id"), d);
        else {
            d.put("userId", userId); d.put("marketplace", "MERCADO_LIVRE"); d.put("displayName", "Mercado Livre"); d.put("createdAt", Instant.now());
            db.insere("AffiliateAccount", d);
        }
    }

    /** Token de acesso pronto: se vencido (ou a menos de 2 min de vencer), renova e grava. */
    public String token(String userId) {
        Object trava = travas.computeIfAbsent(userId, k -> new Object());
        synchronized (trava) {
            Map<String, Object> acc = db.um("SELECT * FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND marketplace = 'MERCADO_LIVRE'", userId).orElse(null);
            if (acc == null || acc.get("accessToken") == null) throw new IllegalStateException("Mercado Livre não conectado: clique em \"Conectar\" no card do Mercado Livre em Configurações.");
            String access, refresh;
            try {
                access = Cripto.decifra((String) acc.get("accessToken"));
                refresh = acc.get("refreshToken") == null ? null : Cripto.decifra((String) acc.get("refreshToken"));
            } catch (RuntimeException e) {
                throw new IllegalStateException("Token do Mercado Livre ilegível: reconecte a conta em Configurações.");
            }
            Instant exp = (Instant) acc.get("expiresAt");
            boolean vencido = exp == null || exp.isBefore(Instant.now().plusSeconds(120));
            if (!vencido) return access;
            if (refresh == null) throw new IllegalStateException("Token do Mercado Livre vencido e sem renovação: reconecte a conta em Configurações.");
            Map<String, Object> r;
            try { r = renovaToken(refresh); }
            catch (RuntimeException e) {
                String m = String.valueOf(e.getMessage());
                throw new IllegalStateException("Não consegui renovar o token do Mercado Livre: " + m + (m.contains("Configurações") ? "." : ". Reconecte a conta em Configurações."));
            }
            salvaTokens(userId, r);
            return String.valueOf(r.get("access_token"));
        }
    }

    // ---------- Link de afiliado ----------

    /** Aceita só os parâmetros ("matt_tool=1&matt_word=x") ou o link inteiro do programa de afiliados. */
    public static String normalizaSufixo(String raw) {
        String s = (raw == null ? "" : raw.trim()).replaceFirst("^[?&]+", "");
        if (s.isEmpty()) return "";
        if (!s.matches("(?i)^https?://.*")) return s;
        try {
            String q = URI.create(s).getRawQuery();
            if (q == null) return "";
            List<String> partes = new ArrayList<>();
            for (String p : q.split("&")) {
                String k = p.split("=", 2)[0];
                if (k.equals("forceInApp") || k.equals("ref") || p.isEmpty()) continue;
                partes.add(p);
            }
            return String.join("&", partes);
        } catch (Exception e) { return ""; }
    }

    /** Aplica o parâmetro de afiliado à URL (mesma regra do painel). */
    public static String aplicaSufixo(String url, String sufixo) {
        String s = normalizaSufixo(sufixo);
        if (s.isEmpty()) return url;
        try {
            URI u = URI.create(url);
            Map<String, String> params = new LinkedHashMap<>();
            if (u.getRawQuery() != null) for (String p : u.getRawQuery().split("&")) if (!p.isEmpty()) {
                String[] kv = p.split("=", 2);
                params.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
            for (String p : s.split("&")) if (!p.isEmpty()) {
                String[] kv = p.split("=", 2);
                params.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
            StringBuilder q = new StringBuilder();
            params.forEach((k, v) -> { if (q.length() > 0) q.append('&'); q.append(enc(k)).append('=').append(enc(v)); });
            String base = url.split("\\?", 2)[0].split("#", 2)[0];
            String frag = u.getRawFragment() != null ? "#" + u.getRawFragment() : "";
            return base + "?" + q + frag;
        } catch (Exception e) {
            return url + (url.contains("?") ? "&" : "?") + s;
        }
    }

    public static String urlCatalogo(String productId) { return "https://www.mercadolivre.com.br/p/" + productId; }

    public static String extraiId(String input) {
        Matcher m = Pattern.compile("MLB-?(\\d{6,})", Pattern.CASE_INSENSITIVE).matcher(input == null ? "" : input);
        return m.find() ? "MLB" + m.group(1) : null;
    }

    // ---------- Chamadas ----------

    private Http.Resposta get(String path, String token) {
        Map<String, String> h = new HashMap<>();
        h.put("accept", "application/json");
        if (token != null) h.put("Authorization", "Bearer " + token);
        return Http.get(API + path, h);
    }

    private static IllegalStateException explica(int status, String recurso) {
        if (status == 401) return new IllegalStateException("O Mercado Livre recusou o token. Reconecte a conta em Configurações.");
        if (status == 403) return new IllegalStateException("O Mercado Livre bloqueou o acesso a \"" + recurso + "\" para este aplicativo (403). A conta está conectada; o bloqueio é do lado do Mercado Livre.");
        if (status == 429) return new IllegalStateException("O Mercado Livre limitou as chamadas por enquanto (429). Tente de novo em alguns minutos.");
        return new IllegalStateException("Mercado Livre respondeu " + status + " em " + recurso + ".");
    }

    private static String foto(Object p) {
        Map<String, Object> m = Texto.mapa(p);
        String u = Texto.str(m.get("url") != null ? m.get("url") : m.get("secure_url"));
        return u == null ? null : u.replaceFirst("^http:", "https:");
    }

    /** Termos mais buscados agora (site inteiro ou de uma categoria). */
    public List<String> tendencias(String userId, String categoryId, int limit) {
        if (soSessao()) throw new IllegalStateException("Os termos mais buscados do Mercado Livre precisavam da conta de desenvolvedor (App ID/Secret), que foi desativada: o Mercado Livre agora funciona só pela sessão de afiliado. Digite os termos da automação.");
        String token = token(userId);
        Http.Resposta r = get("/trends/MLB" + (categoryId != null ? "/" + enc(categoryId) : ""), token);
        if (r.status() == 404) throw new IllegalStateException("Categoria \"" + categoryId + "\" não existe no Mercado Livre.");
        if (r.status() != 200) throw explica(r.status(), "termos mais buscados");
        List<String> out = new ArrayList<>();
        for (Object t : Texto.lista(r.json())) {
            String k = Texto.str(Texto.mapa(t).get("keyword"));
            if (!Texto.vazio(k) && !out.contains(k.trim())) out.add(k.trim());
        }
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    private static List<String> palavras3(String s) {
        List<String> out = new ArrayList<>();
        for (String w : Texto.palavras(s)) if (w.length() >= 3) out.add(w);
        return out;
    }

    private List<String> categoriasPara(String token, String keyword) {
        Http.Resposta r = get("/sites/MLB/domain_discovery/search?q=" + enc(keyword) + "&limit=" + (MAX_CATEGORIAS_POR_TERMO + 1), token);
        if (r.status() != 200 || !(r.json() instanceof List<?>)) return List.of();
        List<String[]> all = new ArrayList<>();
        for (Object o : Texto.lista(r.json())) {
            Map<String, Object> d = Texto.mapa(o);
            if (d.get("category_id") != null) all.add(new String[]{String.valueOf(d.get("category_id")), String.valueOf(d.get("domain_id") == null ? "" : d.get("domain_id"))});
        }
        // O ML devolve sempre "Águas Minerais" em primeiro quando não tem certeza: só fica se for a única opção.
        List<String[]> semAgua = all.stream().filter(d -> !d[1].equals("MLB-MINERAL_WATERS")).toList();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String[] d : semAgua.isEmpty() ? all : semAgua) ids.add(d[0]);
        return ids.stream().limit(MAX_CATEGORIAS_POR_TERMO).toList();
    }

    private List<String> maisVendidos(String token, String categoryId) {
        Http.Resposta r = get("/highlights/MLB/category/" + enc(categoryId), token);
        if (r.status() == 404) throw new IllegalStateException("Categoria \"" + categoryId + "\" não existe no Mercado Livre. Use o código da categoria (ex.: MLB1051).");
        if (r.status() != 200) throw explica(r.status(), "mais vendidos da categoria");
        List<String> out = new ArrayList<>();
        for (Object o : Texto.lista(r.mapa().get("content"))) {
            Map<String, Object> x = Texto.mapa(o);
            if ("PRODUCT".equals(x.get("type")) && x.get("id") != null) out.add(String.valueOf(x.get("id")));
        }
        return out;
    }

    private record Catalogo(String id, String name, String imageUrl) {}

    private Catalogo produto(String token, String id) {
        Http.Resposta p = get("/products/" + id, token);
        Map<String, Object> d = p.mapa();
        if (p.status() != 200 || d.get("id") == null) return null;
        List<Object> pics = Texto.lista(d.get("pictures"));
        return new Catalogo(id, Texto.corta(d.get("name") == null ? "Produto Mercado Livre" : String.valueOf(d.get("name")), 200), pics.isEmpty() ? null : foto(pics.get(0)));
    }

    private List<Catalogo> buscaCatalogo(String token, String keyword, int limit, int offset) {
        Http.Resposta r = get("/products/search?status=active&site_id=MLB&q=" + enc(keyword) + "&limit=" + limit + "&offset=" + offset, token);
        if (r.status() != 200) throw explica(r.status(), "busca no catálogo");
        List<Catalogo> out = new ArrayList<>();
        for (Object o : Texto.lista(r.mapa().get("results"))) {
            Map<String, Object> x = Texto.mapa(o);
            if (x.get("id") == null || "inactive".equals(x.get("status"))) continue;
            List<Object> pics = Texto.lista(x.get("pictures"));
            out.add(new Catalogo(String.valueOf(x.get("id")), Texto.corta(x.get("name") == null ? "Produto Mercado Livre" : String.valueOf(x.get("name")), 200), pics.isEmpty() ? null : foto(pics.get(0))));
        }
        return out;
    }

    private record Anuncio(String itemId, double price, Double oldPrice, boolean lojaOficial) {}

    /** Entre os anúncios do produto, o mais barato (novo). */
    private Anuncio maisBarato(String token, String productId) {
        Http.Resposta r = get("/products/" + productId + "/items?limit=50", token);
        if (r.status() == 403) precoBloqueadoEm = System.currentTimeMillis();
        else if (r.status() == 200) precoBloqueadoEm = 0;
        if (r.status() != 200) return null;
        Anuncio best = null;
        for (Object o : Texto.lista(r.mapa().get("results"))) {
            Map<String, Object> it = Texto.mapa(o);
            Double price = Texto.numero(it.get("price"));
            if (it.get("item_id") == null || price == null || price <= 0) continue;
            if (it.get("condition") != null && !"new".equals(it.get("condition"))) continue;
            if (best == null || price < best.price) {
                Double old = Texto.numero(it.get("original_price"));
                best = new Anuncio(String.valueOf(it.get("item_id")), price, old != null && old > price ? old : null, it.get("official_store_id") != null);
            }
        }
        return best;
    }

    private <T, R> List<R> paralelo(List<T> itens, int max, java.util.function.Function<T, R> fn) {
        Semaphore s = new Semaphore(max);
        List<Future<R>> fs = new ArrayList<>();
        for (T it : itens) fs.add(pool.submit(() -> { s.acquire(); try { return fn.apply(it); } catch (RuntimeException e) { return null; } finally { s.release(); } }));
        List<R> out = new ArrayList<>();
        for (Future<R> f : fs) { try { out.add(f.get()); } catch (Exception e) { out.add(null); } }
        return out;
    }

    /**
     * Busca de ofertas. Quando a busca pela API falha (token recusado, preço bloqueado pelo Mercado Livre), usa a
     * vitrine do portal de afiliados (pedido do usuário em 2026-12-08): ofertas com preço, desconto e comissão, as de
     * maior desconto primeiro e as que combinam com o termo na frente. A vitrine é uma lista só: da 2ª página em
     * diante devolve vazio. Sem vitrine (sem sessão de afiliado, sem oferta), o erro da API sobe como antes.
     */
    public List<Oferta> busca(String userId, String keyword, String categoryId, String sort, int limit, int page, Integer minDiscount) {
        // Com a sessão de afiliado cadastrada, o Mercado Livre funciona só por ela (pedido do usuário em 2026-12-09):
        // a busca é a do portal de afiliados, por termo/categoria, e o App ID/Secret (OAuth) não é mais usado.
        if (soSessao()) {
            if (page > 1) return List.of(); // o portal devolve uma página só por termo
            boolean comDesconto = minDiscount != null && minDiscount > 0;
            List<Oferta> ofertas = new ArrayList<>(afiliado.procura(keyword, categoryId).stream()
                    .filter(o -> !comDesconto || o.desconto() >= minDiscount).toList());
            int lim = Math.min(Math.max(limit <= 0 ? 10 : limit, 1), 50);
            if (ofertas.size() > lim) ofertas = new ArrayList<>(ofertas.subList(0, lim));
            String sufixo = cfg.get("ML_AFFILIATE_SUFFIX");
            Map<String, String> oficiais = afiliado.links(ofertas.stream().map(o -> o.productUrl).toList());
            for (Oferta o : ofertas) { String l = oficiais.get(o.productUrl); o.affiliateUrl = l != null ? l : aplicaSufixo(o.productUrl, sufixo); }
            return ofertas;
        }
        try {
            return buscaApi(userId, keyword, categoryId, sort, limit, page, minDiscount);
        } catch (RuntimeException e) {
            List<Oferta> v = afiliado.vitrine();
            if (v.isEmpty()) throw e;
            if (page > 1) return List.of();
            boolean comDesconto = minDiscount != null && minDiscount > 0;
            // Só o que combina com o termo da automação (2026-12-09: a vitrine é a mesma para todas e mandava bermuda
            // no grupo de Pesca e no Infantil). Nada combinando, o erro da API sobe e a automação busca na Shopee.
            List<Oferta> ofertas = new ArrayList<>(FiltroTermo.combina(keyword, v, true).stream()
                    .filter(o -> !comDesconto || o.desconto() >= minDiscount).toList());
            if (ofertas.isEmpty()) throw e;
            ofertas.sort((a, b) -> b.desconto() - a.desconto());
            int lim = Math.min(Math.max(limit <= 0 ? 10 : limit, 1), 50);
            if (ofertas.size() > lim) ofertas = new ArrayList<>(ofertas.subList(0, lim));
            String sufixo = cfg.get("ML_AFFILIATE_SUFFIX");
            Map<String, String> oficiais = afiliado.links(ofertas.stream().map(o -> o.productUrl).toList());
            for (Oferta o : ofertas) { String l = oficiais.get(o.productUrl); o.affiliateUrl = l != null ? l : aplicaSufixo(o.productUrl, sufixo); }
            return ofertas;
        }
    }

    /** Busca pela API (ver cabeçalho da classe). sort: SALES | RELEVANCE | PRICE_ASC | PRICE_DESC | TRENDING. */
    private List<Oferta> buscaApi(String userId, String keyword, String categoryId, String sort, int limit, int page, Integer minDiscount) {
        String k = keyword == null ? "" : keyword.trim();
        String cat = categoryId == null ? "" : categoryId.trim();
        if (k.isEmpty() && cat.isEmpty()) throw new IllegalStateException("Informe uma palavra-chave ou categoria para buscar no Mercado Livre.");
        if (System.currentTimeMillis() - precoBloqueadoEm < PRECO_BLOQUEADO_MS) throw new IllegalStateException(PRECO_BLOQUEADO);
        String token = token(userId);
        String sufixo = cfg.get("ML_AFFILIATE_SUFFIX");
        int lim = Math.min(Math.max(limit <= 0 ? 10 : limit, 1), 50);
        int pg = Math.max(page, 1);
        boolean comDesconto = minDiscount != null && minDiscount > 0;
        int fetchLimit = Math.min(comDesconto ? lim * 2 : lim + 3, 50);
        int from = (pg - 1) * fetchLimit;

        List<String> cats = !cat.isEmpty() ? List.of(cat) : categoriasPara(token, k);
        List<String> ids;
        if (!cat.isEmpty()) ids = maisVendidos(token, cat);
        else {
            List<List<String>> listas = paralelo(cats, 3, c -> maisVendidos(token, c));
            ids = intercala(listas);
        }
        List<List<String>> trends = new ArrayList<>();
        if ("TRENDING".equals(sort)) {
            for (List<String> l : paralelo(cats, 3, c -> tendencias(userId, c, 30))) if (l != null) for (String t : l) trends.add(palavras3(t));
        }

        List<Catalogo> produtos = new ArrayList<>();
        if (from < ids.size()) {
            List<String> fatia = ids.subList(from, Math.min(ids.size(), from + fetchLimit));
            for (Catalogo c : paralelo(fatia, 5, id -> produto(token, id))) if (c != null) produtos.add(c);
        } else if (!k.isEmpty()) {
            // Mais vendidos acabaram (~20 por categoria): as páginas seguintes vêm do catálogo.
            int primeiraPaginaCatalogo = (int) Math.ceil(ids.size() / (double) fetchLimit) + 1;
            Set<String> vistos = new HashSet<>(ids);
            for (Catalogo c : buscaCatalogo(token, k, 50, (pg - primeiraPaginaCatalogo) * 50)) if (!vistos.contains(c.id)) produtos.add(c);
        }
        if (produtos.isEmpty()) return List.of();

        List<Anuncio> anuncios = paralelo(produtos, 5, p -> maisBarato(token, p.id));
        if (anuncios.stream().allMatch(java.util.Objects::isNull) && System.currentTimeMillis() - precoBloqueadoEm < PRECO_BLOQUEADO_MS)
            throw new IllegalStateException(PRECO_BLOQUEADO);
        List<Oferta> ofertas = new ArrayList<>();
        for (int i = 0; i < produtos.size(); i++) {
            Catalogo p = produtos.get(i);
            Anuncio it = anuncios.get(i);
            if (it == null) continue;
            Integer desconto = it.oldPrice != null ? (int) Math.round((1 - it.price / it.oldPrice) * 100) : null;
            if (comDesconto && (desconto == null ? 0 : desconto) < minDiscount) continue;
            Oferta o = new Oferta();
            o.itemId = p.id; o.title = p.name; o.imageUrl = p.imageUrl;
            o.price = it.price; o.oldPrice = it.oldPrice; o.discountPercent = desconto;
            o.shopName = it.lojaOficial ? "Loja oficial" : null;
            o.productUrl = urlCatalogo(p.id);
            o.affiliateUrl = aplicaSufixo(o.productUrl, sufixo);
            o.marketplace = "MERCADO_LIVRE";
            ofertas.add(o);
        }
        // Com a sessão de afiliado válida, troca pelo link oficial do gerador (uma chamada para a lista toda;
        // o que já foi gerado vem do cache). O que não vier fica com o link de sufixo acima.
        Map<String, String> oficiais = afiliado.links(ofertas.stream().map(o -> o.productUrl).toList());
        for (Oferta o : ofertas) { String l = oficiais.get(o.productUrl); if (l != null) o.affiliateUrl = l; }
        if ("PRICE_ASC".equals(sort)) ofertas.sort(Comparator.comparingDouble(o -> o.price == null ? 0 : o.price));
        else if ("PRICE_DESC".equals(sort)) ofertas.sort((a, b) -> Double.compare(b.price == null ? 0 : b.price, a.price == null ? 0 : a.price));
        else if ("TRENDING".equals(sort) && !trends.isEmpty()) {
            Map<String, Integer> score = new HashMap<>();
            for (Oferta o : ofertas) score.put(o.itemId, pontuacaoTendencia(o.title, trends));
            ofertas.sort((a, b) -> score.get(b.itemId) - score.get(a.itemId)); // estável: empate mantém a ordem de vendas
        }
        return ofertas.size() > lim ? new ArrayList<>(ofertas.subList(0, lim)) : ofertas;
    }

    private static int pontuacaoTendencia(String title, List<List<String>> trends) {
        List<String> t = palavras3(title);
        int n = 0;
        for (List<String> term : trends) if (!term.isEmpty() && t.containsAll(term)) n++;
        return n;
    }

    private static List<String> intercala(List<List<String>> listas) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        int max = 0;
        for (List<String> l : listas) if (l != null) max = Math.max(max, l.size());
        for (int i = 0; i < max; i++) for (List<String> l : listas) if (l != null && i < l.size()) out.add(l.get(i));
        return new ArrayList<>(out);
    }

    // ---------- Importação por link ----------

    private Map<String, Object> item(String itemId, String token) {
        Http.Resposta r = get("/items/" + enc(itemId), token);
        if (r.status() == 403 || r.status() == 404) return null;
        if (!r.ok()) throw new IllegalStateException("Mercado Livre respondeu " + r.status() + ".");
        Map<String, Object> d = r.mapa();
        Double price = Texto.positivo(d.get("price")), old = Texto.positivo(d.get("original_price"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("externalId", d.get("id"));
        out.put("title", d.get("title"));
        out.put("productUrl", d.get("permalink"));
        out.put("imageUrl", d.get("thumbnail") == null ? null : String.valueOf(d.get("thumbnail")).replaceFirst("^http:", "https:"));
        out.put("price", price); out.put("oldPrice", old);
        out.put("discountPercent", old != null && price != null && old > price ? (int) Math.round((1 - price / old) * 100) : null);
        out.put("description", d.get("subtitle"));
        return out;
    }

    private Map<String, Object> produtoCatalogo(String productId, String token) {
        Http.Resposta r = get("/products/" + enc(productId), token);
        if (r.status() == 403 || r.status() == 404) return null;
        if (!r.ok()) throw new IllegalStateException("Mercado Livre respondeu " + r.status() + ".");
        Map<String, Object> d = r.mapa();
        if (d.get("id") == null) return null;
        Double price = null, old = null;
        Http.Resposta items = get("/products/" + enc(productId) + "/items?limit=50", token);
        if (items.ok()) for (Object o : Texto.lista(items.mapa().get("results"))) {
            Map<String, Object> it = Texto.mapa(o);
            Double p = Texto.positivo(it.get("price"));
            if (p == null || (it.get("condition") != null && !"new".equals(it.get("condition")))) continue;
            if (price == null || p < price) { price = p; Double op = Texto.positivo(it.get("original_price")); old = op != null && op > p ? op : null; }
        }
        List<Object> pics = Texto.lista(d.get("pictures"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("externalId", d.get("id"));
        out.put("title", Texto.corta(d.get("name") == null ? "Produto Mercado Livre" : String.valueOf(d.get("name")), 200));
        out.put("productUrl", urlCatalogo(String.valueOf(d.get("id"))));
        out.put("imageUrl", pics.isEmpty() ? null : foto(pics.get(0)));
        out.put("price", price); out.put("oldPrice", old);
        out.put("discountPercent", old != null && price != null && old > price ? (int) Math.round((1 - price / old) * 100) : null);
        out.put("description", Texto.mapa(d.get("short_description")).get("content"));
        return out;
    }

    /** Dados de um anúncio ou produto de catálogo pelo id (tenta os dois). */
    public Map<String, Object> importa(String itemId, String token) {
        Map<String, Object> a = null, b = null;
        try { a = item(itemId, token); } catch (RuntimeException ignorado) { }
        try { b = produtoCatalogo(itemId, token); } catch (RuntimeException ignorado) { }
        Map<String, Object> found = a != null ? a : b;
        if (found != null) return found;
        throw new IllegalStateException("O Mercado Livre não libera os dados desse anúncio para o aplicativo (403). Use o link da página de catálogo (mercadolivre.com.br/p/MLB...) ou cadastre o produto manualmente.");
    }
}
