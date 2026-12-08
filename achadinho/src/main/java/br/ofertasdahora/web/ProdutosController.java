package br.ofertasdahora.web;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Linhas (listas) de produtos, produtos e importação por link (manual, Mercado Livre, Amazon). */
@RestController
public class ProdutosController {
    private final Db db;
    private final MercadoLivre ml;
    private final Amazon amazon;
    private final Busca busca;

    public ProdutosController(Db db, MercadoLivre ml, Amazon amazon, Busca busca) {
        this.db = db; this.ml = ml; this.amazon = amazon; this.busca = busca;
    }

    private Map<String, Object> lista(String id, String userId) {
        return db.um("SELECT * FROM \"ProductList\" WHERE id = :p0 AND \"userId\" = :p1", id, userId).orElseThrow(() -> ErroHttp.naoEncontrado("Lista não encontrada."));
    }

    private boolean produtoDoUsuario(String id, String userId) {
        return db.um("SELECT p.id FROM \"Product\" p JOIN \"AffiliateAccount\" a ON a.id = p.\"accountId\" WHERE p.id = :p0 AND a.\"userId\" = :p1", id, userId).isPresent();
    }

    @GetMapping("/api/lists")
    public List<Map<String, Object>> listas(HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        List<Map<String, Object>> lists = db.lista("SELECT * FROM \"ProductList\" WHERE \"userId\" = :p0 ORDER BY \"createdAt\" DESC", userId);
        if (lists.isEmpty()) return lists;
        List<String> ids = lists.stream().map(l -> (String) l.get("id")).toList();
        Map<String, List<Map<String, Object>>> porLista = new HashMap<>();
        for (Map<String, Object> r : db.lista("SELECT lp.\"listId\", p.* FROM \"ListProduct\" lp JOIN \"Product\" p ON p.id = lp.\"productId\" WHERE lp.\"listId\" IN (:p0)", ids)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("listId", r.get("listId")); item.put("productId", r.get("id"));
            Map<String, Object> p = new LinkedHashMap<>(r); p.remove("listId");
            item.put("product", p);
            porLista.computeIfAbsent((String) r.get("listId"), k -> new ArrayList<>()).add(item);
        }
        for (Map<String, Object> l : lists) l.put("products", porLista.getOrDefault(l.get("id"), List.of()));
        return lists;
    }

    @PostMapping("/api/lists")
    public ResponseEntity<Map<String, Object>> criaLista(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String id = db.insere("ProductList", mapa("userId", Usuario.de(req).id(), "name", b.obrigatorio("name", 2, 200), "description", b.textoAparado("description"), "createdAt", Instant.now()));
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"ProductList\" WHERE id = :p0", id).orElseThrow());
    }

    @PostMapping("/api/lists/{id}/products")
    public ResponseEntity<Map<String, Object>> poeNaLista(@PathVariable String id, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        String productId = new Corpo(corpo).obrigatorio("productId", 1, 100);
        lista(id, userId);
        if (!produtoDoUsuario(productId, userId)) throw ErroHttp.naoEncontrado("Produto não encontrado.");
        db.executa("INSERT INTO \"ListProduct\" (\"listId\", \"productId\") VALUES (:p0, :p1) ON CONFLICT DO NOTHING", id, productId);
        return ResponseEntity.status(201).body(Map.of("listId", id, "productId", productId));
    }

    @DeleteMapping("/api/lists/{id}")
    public Map<String, Object> apagaLista(@PathVariable String id, @RequestParam(required = false) String force, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        lista(id, userId);
        List<String> usadas = db.lista("SELECT name FROM \"Automation\" WHERE \"listId\" = :p0", id).stream().map(a -> (String) a.get("name")).toList();
        boolean forca = "1".equals(force) || "true".equals(force);
        if (!usadas.isEmpty() && !forca) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("error", "Linha usada pela automação: " + String.join(", ", usadas) + ".");
            e.put("usedBy", usadas);
            throw new ErroHttpComDados(409, e);
        }
        // Automation.listId é opcional (SetNull): as automações ficam sem linha e seguem funcionando.
        db.executa("DELETE FROM \"ProductList\" WHERE id = :p0", id);
        return Map.of("ok", true, "detached", usadas.size());
    }

    @DeleteMapping("/api/lists/{id}/products/{productId}")
    public Map<String, Object> tiraDaLista(@PathVariable String id, @PathVariable String productId, HttpServletRequest req) {
        lista(id, Usuario.de(req).id());
        db.executa("DELETE FROM \"ListProduct\" WHERE \"listId\" = :p0 AND \"productId\" = :p1", id, productId);
        return Map.of("ok", true);
    }

    @DeleteMapping("/api/products/{id}")
    public Map<String, Object> apagaProduto(@PathVariable String id, HttpServletRequest req) {
        if (!produtoDoUsuario(id, Usuario.de(req).id())) throw ErroHttp.naoEncontrado("Produto não encontrado.");
        db.executa("DELETE FROM \"Product\" WHERE id = :p0", id);
        return Map.of("ok", true);
    }

    @GetMapping("/api/products")
    public List<Map<String, Object>> produtos(HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        List<Map<String, Object>> rows = db.lista("SELECT p.* FROM \"Product\" p JOIN \"AffiliateAccount\" a ON a.id = p.\"accountId\" WHERE a.\"userId\" = :p0 ORDER BY p.\"createdAt\" DESC", userId);
        if (rows.isEmpty()) return rows;
        List<String> ids = rows.stream().map(r -> (String) r.get("id")).toList();
        Map<String, List<Map<String, Object>>> linhas = new HashMap<>();
        for (Map<String, Object> r : db.lista("SELECT lp.\"productId\", l.id, l.name FROM \"ListProduct\" lp JOIN \"ProductList\" l ON l.id = lp.\"listId\" WHERE lp.\"productId\" IN (:p0)", ids)) {
            linhas.computeIfAbsent((String) r.get("productId"), k -> new ArrayList<>()).add(Map.of("id", r.get("id"), "name", r.get("name")));
        }
        // Quantas vezes cada produto já saiu e quando foi o último envio.
        Map<String, Map<String, Object>> sent = new HashMap<>();
        for (Map<String, Object> r : db.lista("SELECT \"productId\", count(*) AS n, max(\"sentAt\") AS last FROM \"PromotionJob\" WHERE \"productId\" IN (:p0) AND status = 'SENT' GROUP BY \"productId\"", ids)) sent.put((String) r.get("productId"), r);
        // Mesmo título em anúncios diferentes: o robô trata como o mesmo produto.
        Map<String, Integer> keyCount = new HashMap<>();
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> r : rows) { String k = TituloChave.chave((String) r.get("title")); keys.add(k); if (!k.isEmpty()) keyCount.merge(k, 1, Integer::sum); }
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> p = rows.get(i);
            Map<String, Object> s = sent.get(p.get("id"));
            String k = keys.get(i);
            p.put("lines", linhas.getOrDefault(p.get("id"), List.of()));
            p.put("sentCount", s == null ? 0 : ((Number) s.get("n")).intValue());
            p.put("lastSentAt", s == null ? null : s.get("last"));
            p.put("titleKey", k);
            p.put("sameTitleCount", k.isEmpty() ? 0 : keyCount.get(k) - 1);
        }
        return rows;
    }

    @PostMapping("/api/products/bulk-delete")
    public Map<String, Object> apagaVarios(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        List<String> ids = new Corpo(corpo).listaTexto("ids");
        if (ids.isEmpty() || ids.size() > 500) throw ErroHttp.invalido("Informe de 1 a 500 produtos.");
        int n = db.executa("DELETE FROM \"Product\" WHERE id IN (:p0) AND \"accountId\" IN (SELECT id FROM \"AffiliateAccount\" WHERE \"userId\" = :p1)", ids, Usuario.de(req).id());
        return Map.of("deleted", n);
    }

    @PostMapping("/api/products/import/manual")
    public ResponseEntity<Map<String, Object>> importaManual(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String marketplace = b.textoAparado("marketplace");
        if (!Lojas.valida(marketplace)) throw ErroHttp.invalido("Loja inválida.");
        String userId = Usuario.de(req).id();
        // Cadastro manual não passa por OAuth: o link de afiliado já vem pronto do painel da loja.
        String accountId = busca.conta(userId, marketplace, Lojas.nome(marketplace) + " (cadastro manual)");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("accountId", accountId); d.put("marketplace", marketplace);
        d.put("title", b.obrigatorio("title", 2, 500));
        d.put("productUrl", b.url("productUrl", true)); d.put("affiliateUrl", b.url("affiliateUrl", true));
        // Só Mercado Livre: com a sessão de afiliado válida, o link gravado é o oficial do gerador.
        if ("MERCADO_LIVRE".equals(marketplace)) d.put("affiliateUrl", ml.afiliado().preferido((String) d.get("productUrl"), (String) d.get("affiliateUrl")));
        d.put("imageUrl", b.url("imageUrl", false)); d.put("videoUrl", b.url("videoUrl", false));
        d.put("price", b.preco("price")); d.put("oldPrice", b.preco("oldPrice"));
        d.put("discountPercent", b.inteiro("discountPercent")); d.put("couponText", b.textoAparado("couponText"));
        d.put("active", true); d.put("createdAt", Instant.now()); d.put("updatedAt", Instant.now());
        String id = db.insere("Product", d);
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"Product\" WHERE id = :p0", id).orElseThrow());
    }

    @PostMapping("/api/products/import/mercadolivre")
    public ResponseEntity<Map<String, Object>> importaMl(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String url = b.url("url", true), affiliateUrl = b.url("affiliateUrl", true);
        String mlId = MercadoLivre.extraiId(url);
        if (mlId == null) throw ErroHttp.invalido("Não foi possível identificar o ID MLB da URL.");
        String userId = Usuario.de(req).id();
        Map<String, Object> account = db.um("SELECT id FROM \"AffiliateAccount\" WHERE \"userId\" = :p0 AND marketplace = 'MERCADO_LIVRE'", userId).orElseThrow(() -> ErroHttp.invalido("Conta Mercado Livre não configurada."));
        String token = null;
        try { token = ml.token(userId); } catch (RuntimeException ignorado) { }
        Map<String, Object> item;
        try { item = ml.importa(mlId, token); } catch (RuntimeException e) { throw ErroHttp.invalido(e.getMessage()); }
        Map<String, Object> d = new LinkedHashMap<>(item);
        // Sessão de afiliado válida: grava o link oficial do gerador; senão fica o link que veio do painel.
        d.put("affiliateUrl", ml.afiliado().preferido(url, affiliateUrl)); d.put("accountId", account.get("id")); d.put("marketplace", "MERCADO_LIVRE");
        d.put("active", true); d.put("createdAt", Instant.now()); d.put("updatedAt", Instant.now());
        String id = db.insere("Product", d);
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"Product\" WHERE id = :p0", id).orElseThrow());
    }

    /** Link da Amazon (inteiro ou amzn.to): troca o rastreio pela tag do usuário. */
    @PostMapping("/api/products/import/amazon")
    public ResponseEntity<Map<String, Object>> importaAmazon(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String url0 = b.url("url", true);
        if (!Amazon.ehAmazon(url0)) throw ErroHttp.invalido("Esse link não é da Amazon.");
        String tag = amazon.tag();
        if (tag.isEmpty()) throw ErroHttp.invalido("Salve sua tag de associado da Amazon (ex.: seunome-20) em Configurações antes de importar.");
        String url = Amazon.expande(url0);
        String asin = Amazon.extraiAsin(url);
        Oferta item = null;
        if (asin != null) { try { item = amazon.item(asin); } catch (RuntimeException ignorado) { item = null; } }
        String title = item != null ? item.title : b.textoAparado("title");
        if (title == null || title.isEmpty()) throw ErroHttp.invalido("Informe o nome do produto (a busca automática da Amazon ainda não está liberada para sua conta).");
        Double price = item != null && item.price != null ? item.price : b.preco("price");
        Double oldPrice = item != null && item.oldPrice != null ? item.oldPrice : b.preco("oldPrice");
        String userId = Usuario.de(req).id();
        String accountId = busca.conta(userId, "AMAZON", "Amazon Associados");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("title", title);
        d.put("imageUrl", item != null && item.imageUrl != null ? item.imageUrl : b.url("imageUrl", false));
        d.put("productUrl", asin != null ? "https://www.amazon.com.br/dp/" + asin : url);
        d.put("affiliateUrl", Amazon.linkAfiliado(url, tag));
        d.put("price", price); d.put("oldPrice", oldPrice);
        d.put("discountPercent", item != null && item.discountPercent != null ? item.discountPercent : price != null && oldPrice != null && oldPrice > price ? (int) Math.round((1 - price / oldPrice) * 100) : null);
        d.put("couponText", b.textoAparado("couponText")); d.put("active", true); d.put("updatedAt", Instant.now());
        Optional<Map<String, Object>> existing = asin == null ? Optional.empty() : db.um("SELECT id FROM \"Product\" WHERE \"accountId\" = :p0 AND \"externalId\" = :p1", accountId, asin);
        String id;
        if (existing.isPresent()) { id = (String) existing.get().get("id"); db.atualiza("Product", id, d); }
        else { d.put("accountId", accountId); d.put("marketplace", "AMAZON"); d.put("externalId", asin); d.put("createdAt", Instant.now()); id = db.insere("Product", d); }
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"Product\" WHERE id = :p0", id).orElseThrow());
    }

    static Map<String, Object> mapa(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
