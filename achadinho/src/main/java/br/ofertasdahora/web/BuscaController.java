package br.ofertasdahora.web;

import br.ofertasdahora.auth.Cripto;
import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.cupons.Cupons;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.*;
import br.ofertasdahora.ofertas.Modelo;
import br.ofertasdahora.util.Hex;
import br.ofertasdahora.util.Texto;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Busca nas lojas, tendências e categorias do ML, prévia da oferta, relatório de vendas e conexão do Mercado Livre. */
@RestController
public class BuscaController {
    private final Db db;
    private final Busca busca;
    private final MercadoLivre ml;
    private final MlCategorias categorias;
    private final Cupons cupons;
    private final Relatorios relatorios;
    private final Configuracoes cfg;

    public BuscaController(Db db, Busca busca, MercadoLivre ml, MlCategorias categorias, Cupons cupons, Relatorios relatorios, Configuracoes cfg) {
        this.db = db; this.busca = busca; this.ml = ml; this.categorias = categorias; this.cupons = cupons; this.relatorios = relatorios; this.cfg = cfg;
    }

    @GetMapping("/api/mercadolivre/trends")
    public Map<String, Object> tendencias(@RequestParam(required = false) String categoryId, HttpServletRequest req) {
        String cat = categoryId != null && categoryId.matches("(?i)MLB\\d+") ? categoryId.toUpperCase() : null;
        return Map.of("keywords", ml.tendencias(Usuario.de(req).id(), cat, 30));
    }

    @GetMapping("/api/categories/search")
    public Map<String, Object> categorias(@RequestParam String q, HttpServletRequest req) {
        String t = q.trim();
        if (t.length() < 2 || t.length() > 80) throw ErroHttp.invalido("Digite de 2 a 80 caracteres.");
        Map<String, Object> out = new LinkedHashMap<>(categorias.procura(t, 40));
        List<Map<String, Object>> grupos = new ArrayList<>();
        for (Object o : Texto.lista(out.get("groups"))) grupos.add(new LinkedHashMap<>(Texto.mapa(o)));
        // Categoria sem subcategoria (ex.: "Perfumes") virava um botão só: completa com os termos mais procurados dela.
        String userId = Usuario.de(req).id();
        List<String> palavrasQ = new ArrayList<>();
        for (String w : Texto.palavras(t)) if (w.length() >= 3) palavrasQ.add(w.length() >= 6 ? w.substring(0, w.length() - 2) : w);
        LinkedHashSet<String> ligados = new LinkedHashSet<>();
        int consultas = 0;
        for (Map<String, Object> g : grupos) {
            if (consultas >= 3) break;
            if (!Texto.lista(g.get("children")).isEmpty()) continue;
            String id = String.valueOf(g.get("id"));
            if (!id.matches("MLB\\d+")) continue;
            consultas++;
            List<String> trends;
            try { trends = ml.tendencias(userId, id, 30); } catch (RuntimeException e) { continue; }
            List<Map<String, Object>> filhos = new ArrayList<>();
            for (String k : trends) {
                filhos.add(new LinkedHashMap<>(Map.of("id", "t:" + k, "name", k)));
                String kf = Texto.fold(k);
                if (palavrasQ.stream().anyMatch(kf::contains)) ligados.add(k);
            }
            g.put("children", filhos);
        }
        // Primeiro grupo: o que foi digitado ("perfume importado"), com os mais procurados que têm essas palavras.
        Map<String, Object> digitado = new LinkedHashMap<>();
        digitado.put("id", "busca"); digitado.put("name", t); digitado.put("path", List.of("O que você digitou"));
        List<Map<String, Object>> filhosDigitado = new ArrayList<>();
        for (String k : ligados) if (!Texto.fold(k).equals(Texto.fold(t))) filhosDigitado.add(new LinkedHashMap<>(Map.of("id", "d:" + k, "name", k)));
        digitado.put("children", filhosDigitado);
        grupos.add(0, digitado);
        out.put("groups", grupos);
        return out;
    }

    @PostMapping("/api/shopee/search")
    public Map<String, Object> buscar(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        Map<String, Object> rule = new HashMap<>();
        String m = b.textoAparado("marketplace");
        if (m != null && !m.isEmpty()) { if (!Lojas.valida(m)) throw ErroHttp.invalido("Loja inválida."); rule.put("marketplace", m); }
        List<String> ms = b.listaTexto("marketplaces");
        if (!ms.isEmpty()) { for (String x : ms) if (!Lojas.valida(x)) throw ErroHttp.invalido("Loja inválida."); rule.put("marketplaces", ms); }
        if (b.tem("keyword")) rule.put("keyword", b.texto("keyword"));
        if (b.tem("keywords")) rule.put("keywords", b.listaTexto("keywords"));
        Object cat = b.valor("categoryId");
        if (cat != null && !String.valueOf(cat).isEmpty()) rule.put("categoryId", cat);
        if (b.tem("sort")) rule.put("sort", b.textoAparado("sort"));
        if (b.tem("sorts")) rule.put("sorts", b.listaTexto("sorts"));
        Integer limit = b.inteiro("limit");
        if (limit != null) rule.put("limit", Math.min(Math.max(limit, 1), 50));
        Integer minDiscount = b.inteiro("minDiscount");
        if (minDiscount != null) rule.put("minDiscount", Math.min(Math.max(minDiscount, 0), 99));
        Integer minSales = b.inteiro("minSales");
        if (minSales != null && minSales > 0) rule.put("minSales", Math.min(minSales, 1_000_000));
        // "Mostrar mais opções" no teste de busca pede a página seguinte (até a 10ª).
        Integer page = b.inteiro("page");
        int pagina = page == null ? 1 : Math.min(Math.max(page, 1), 10);
        return Map.of("offers", busca.busca(Usuario.de(req).id(), rule, pagina));
    }

    @PostMapping("/api/offers/preview")
    public Map<String, Object> previa(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        String productId = b.obrigatorio("productId", 1, 100);
        Map<String, Object> p = db.um("SELECT p.* FROM \"Product\" p JOIN \"AffiliateAccount\" a ON a.id = p.\"accountId\" WHERE p.id = :p0 AND a.\"userId\" = :p1", productId, userId).orElseThrow(() -> ErroHttp.naoEncontrado("Produto não encontrado."));
        Modelo.Produto mp = new Modelo.Produto();
        mp.title = (String) p.get("title");
        mp.price = Texto.numero(p.get("price")); mp.oldPrice = Texto.numero(p.get("oldPrice"));
        Double dp = Texto.numero(p.get("discountPercent")); mp.discountPercent = dp == null ? null : dp.intValue();
        mp.couponText = p.get("couponText") != null ? (String) p.get("couponText") : Cupons.escolhe(cupons.paraProdutos(userId), (String) p.get("marketplace"), mp.price);
        mp.affiliateUrl = (String) p.get("affiliateUrl"); mp.marketplace = (String) p.get("marketplace");
        String template = b.texto("template");
        return Map.of("text", Modelo.renderiza(template == null || template.isBlank() ? Modelo.padrao() : template, mp));
    }

    /** Vendas e comissão da conta Shopee inteira: só administrador. */
    @GetMapping("/api/reports/sales")
    public Map<String, Object> vendas(@RequestParam(defaultValue = "30d") String period, @RequestParam(required = false) String refresh, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        String p = List.of("today", "7d", "30d", "month", "prev_month").contains(period) ? period : "30d";
        if ("1".equals(refresh)) relatorios.limpaCache();
        return relatorios.vendas(p);
    }

    // ---------- Mercado Livre: OAuth ----------

    @GetMapping("/api/integrations/mercadolivre/connect")
    public Map<String, Object> conectarMl(HttpServletRequest req) {
        if (!cfg.tem("ML_CLIENT_ID", "ML_CLIENT_SECRET")) throw ErroHttp.invalido("Preencha App ID e Secret do Mercado Livre e salve antes de conectar.");
        String state = Hex.aleatorio(32);
        MercadoLivre.Pkce pk = MercadoLivre.pkce();
        db.insere("OAuthState", Map.of("provider", "MERCADO_LIVRE", "userId", Usuario.de(req).id(), "stateHash", Hex.sha256(state), "codeVerifier", pk.verifier(),
                "expiresAt", Instant.now().plusSeconds(600), "createdAt", Instant.now()));
        return Map.of("authorizationUrl", ml.urlAutorizacao(state, pk.challenge()));
    }

    @GetMapping(value = "/api/integrations/mercadolivre/callback", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> retornoMl(@RequestParam(required = false) String state, @RequestParam(required = false) String code) {
        if (state == null || state.isEmpty() || code == null || code.isEmpty()) return ResponseEntity.status(400).body("OAuth incompleto.");
        Map<String, Object> oauth = db.um("SELECT * FROM \"OAuthState\" WHERE provider = 'MERCADO_LIVRE' AND \"stateHash\" = :p0 AND \"consumedAt\" IS NULL AND \"expiresAt\" > :p1", Hex.sha256(state), Instant.now()).orElse(null);
        if (oauth == null) return ResponseEntity.status(400).body("State inválido ou expirado.");
        Map<String, Object> token = ml.trocaCodigo(code, (String) oauth.get("codeVerifier"));
        ml.salvaTokens((String) oauth.get("userId"), token);
        db.atualiza("OAuthState", (String) oauth.get("id"), Map.of("consumedAt", Instant.now()));
        return ResponseEntity.ok("<h2>Mercado Livre conectado com sucesso.</h2><p>Você pode fechar esta janela e voltar ao Robô de Ofertas 2.0.</p>");
    }

    @PostMapping("/api/integrations/mercadolivre/refresh")
    public Map<String, Object> renovaMl(HttpServletRequest req) {
        Map<String, Object> acc = db.um("SELECT * FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND marketplace = 'MERCADO_LIVRE'", Usuario.de(req).id()).orElse(null);
        if (acc == null || acc.get("refreshToken") == null) throw ErroHttp.invalido("Mercado Livre não conectado.");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("connected", true); r.put("expiresAt", acc.get("expiresAt"));
        return r;
    }

    // ---------- Mercado Livre: sessão de afiliado (cookies + etiqueta) e link oficial ----------

    /** Situação da sessão para o card do Mercado Livre (nunca devolve os cookies). */
    @GetMapping("/api/integrations/mercadolivre/session")
    public Map<String, Object> sessaoMl() { return ml.afiliado().situacao(); }

    /** "Testar conexão": gera um link de verdade com os cookies e a etiqueta salvos. */
    @PostMapping("/api/integrations/mercadolivre/session/test")
    public Map<String, Object> testaSessaoMl(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        return ml.afiliado().testa();
    }

    /** Link de afiliado de qualquer endereço do Mercado Livre (oficial se a sessão estiver válida; senão com o sufixo). */
    @PostMapping("/api/integrations/mercadolivre/link")
    public Map<String, Object> linkMl(@RequestBody(required = false) Map<String, Object> corpo) {
        String url = new Corpo(corpo).url("url", true);
        if (!MlAfiliado.ehMercadoLivre(url)) throw ErroHttp.invalido("Cole um link do Mercado Livre (https://www.mercadolivre.com.br/...).");
        String oficial = ml.afiliado().link(url);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("link", oficial != null ? oficial : ml.linkAfiliado(url));
        r.put("official", oficial != null);
        return r;
    }

    /** Só para conferir que os tokens gravados pelo Node abrem no Java (usado em testes). */
    static boolean abre(String cifrado) { try { Cripto.decifra(cifrado); return true; } catch (RuntimeException e) { return false; } }
}
