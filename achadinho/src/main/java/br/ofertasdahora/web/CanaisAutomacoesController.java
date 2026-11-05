package br.ofertasdahora.web;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Busca;
import br.ofertasdahora.ofertas.Agenda;
import br.ofertasdahora.util.Texto;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Canais (grupos, Telegram), automações, fila, histórico e envios. */
@RestController
public class CanaisAutomacoesController {
    private final Db db;
    private final br.ofertasdahora.ofertas.Automacoes automacoes;

    public CanaisAutomacoesController(Db db, br.ofertasdahora.ofertas.Automacoes automacoes) {
        this.db = db;
        this.automacoes = automacoes;
    }

    private Map<String, Object> canal(String id, String userId) {
        return db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1", id, userId).orElseThrow(() -> ErroHttp.naoEncontrado("Canal não encontrado."));
    }

    private Map<String, Object> automacao(String id, String userId) {
        return db.um("SELECT * FROM \"Automation\" WHERE id = :p0 AND \"userId\" = :p1", id, userId).orElseThrow(() -> ErroHttp.naoEncontrado("Automação não encontrada."));
    }

    // ---------- Canais ----------

    @GetMapping("/api/channels")
    public List<Map<String, Object>> canais(HttpServletRequest req) {
        return db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 ORDER BY \"createdAt\" DESC", Usuario.de(req).id());
    }

    @PostMapping("/api/channels")
    public ResponseEntity<Map<String, Object>> criaCanal(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String type = b.textoAparado("type");
        if (type == null || !List.of("WHATSAPP", "WHATSAPP_GROUP", "INSTAGRAM", "TELEGRAM").contains(type)) throw ErroHttp.invalido("Tipo de canal inválido.");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("userId", Usuario.de(req).id()); d.put("type", type);
        d.put("name", b.obrigatorio("name", 2, 200)); d.put("destination", b.obrigatorio("destination", 2, 500));
        d.put("enabled", true); d.put("configJson", b.valor("configJson")); d.put("createdAt", Instant.now());
        String id = db.insere("Channel", d);
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"Channel\" WHERE id = :p0", id).orElseThrow());
    }

    @PatchMapping("/api/channels/{id}")
    public Map<String, Object> alteraCanal(@PathVariable String id, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        canal(id, Usuario.de(req).id());
        Corpo b = new Corpo(corpo);
        Map<String, Object> d = new LinkedHashMap<>();
        if (b.tem("name")) d.put("name", b.obrigatorio("name", 2, 200));
        if (b.tem("destination")) d.put("destination", b.obrigatorio("destination", 2, 500));
        if (b.tem("enabled")) d.put("enabled", b.booleano("enabled"));
        db.atualiza("Channel", id, d);
        return db.um("SELECT * FROM \"Channel\" WHERE id = :p0", id).orElseThrow();
    }

    @DeleteMapping("/api/channels/{id}")
    public Map<String, Object> apagaCanal(@PathVariable String id, HttpServletRequest req) {
        canal(id, Usuario.de(req).id());
        db.executa("DELETE FROM \"Channel\" WHERE id = :p0", id);
        return Map.of("ok", true);
    }

    // ---------- Automações ----------

    @GetMapping("/api/automations")
    public List<Map<String, Object>> automacoes(HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        List<Map<String, Object>> list = db.lista("SELECT * FROM \"Automation\" WHERE \"userId\" = :p0 ORDER BY \"updatedAt\" DESC", userId);
        if (list.isEmpty()) return list;
        List<String> ids = list.stream().map(a -> (String) a.get("id")).toList();
        Map<String, Map<String, Object>> listas = new HashMap<>();
        for (Map<String, Object> l : db.lista("SELECT * FROM \"ProductList\" WHERE id IN (SELECT \"listId\" FROM \"Automation\" WHERE id IN (:p0) AND \"listId\" IS NOT NULL)", ids)) listas.put((String) l.get("id"), l);
        Map<String, Long> jobs = new HashMap<>();
        for (Map<String, Object> r : db.lista("SELECT \"automationId\", count(*) AS n FROM \"PromotionJob\" WHERE \"automationId\" IN (:p0) GROUP BY \"automationId\"", ids)) jobs.put((String) r.get("automationId"), ((Number) r.get("n")).longValue());
        // Último disparo do agendador, para a tela mostrar "agendada · último às 10:30".
        Map<String, Map<String, Object>> lastRuns = new HashMap<>();
        for (Map<String, Object> r : db.lista("SELECT DISTINCT ON (\"automationId\") \"automationId\", \"createdAt\", status, message FROM \"AutomationLog\" WHERE \"automationId\" IN (:p0) AND action = 'RUN' ORDER BY \"automationId\", \"createdAt\" DESC", ids)) lastRuns.put((String) r.get("automationId"), r);
        for (Map<String, Object> a : list) {
            String id = (String) a.get("id");
            a.put("list", a.get("listId") == null ? null : listas.get(a.get("listId")));
            a.put("_count", Map.of("jobs", jobs.getOrDefault(id, 0L)));
            a.put("scheduleText", Agenda.descreve(Texto.mapa(a.get("scheduleJson"))));
            a.put("lastRun", lastRuns.get(id));
        }
        return list;
    }

    /** Automação com busca ganha a própria "linha" de produtos, separada das outras. */
    private String linhaDaAutomacao(String userId, String name, Map<String, Object> rules) {
        Map<String, Object> search = Texto.mapa(rules.get("shopeeSearch"));
        Optional<Map<String, Object>> existing = db.um("SELECT id FROM \"ProductList\" WHERE \"userId\" = :p0 AND name = :p1", userId, name);
        if (existing.isPresent()) return (String) existing.get().get("id");
        return db.insere("ProductList", ProdutosController.mapa("userId", userId, "name", name, "description", "Linha da automação \"" + name + "\" (" + Busca.descreve(search) + ")", "createdAt", Instant.now()));
    }

    @PostMapping("/api/automations")
    public ResponseEntity<Map<String, Object>> criaAutomacao(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        String name = b.obrigatorio("name", 2, 200), template = b.obrigatorio("template", 2, 5000);
        String listId = b.textoAparado("listId");
        if (listId != null && listId.isEmpty()) listId = null;
        if (listId != null && db.um("SELECT id FROM \"ProductList\" WHERE id = :p0 AND \"userId\" = :p1", listId, userId).isEmpty()) throw ErroHttp.invalido("Lista inválida.");
        Map<String, Object> rules = b.objeto("rulesJson");
        if (listId == null && rules != null && Busca.temBusca(rules)) listId = linhaDaAutomacao(userId, name, rules);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("userId", userId); d.put("name", name); d.put("description", b.textoAparado("description")); d.put("template", template);
        d.put("scheduleJson", b.valor("scheduleJson")); d.put("rulesJson", b.valor("rulesJson")); d.put("listId", listId);
        String tz = b.textoAparado("timezone"); d.put("timezone", tz == null || tz.isEmpty() ? "America/Sao_Paulo" : tz);
        d.put("status", "DRAFT"); d.put("createdAt", Instant.now()); d.put("updatedAt", Instant.now());
        String id = db.insere("Automation", d);
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"Automation\" WHERE id = :p0", id).orElseThrow());
    }

    @PatchMapping("/api/automations/{id}")
    public Map<String, Object> alteraAutomacao(@PathVariable String id, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Map<String, Object> found = automacao(id, userId);
        Corpo b = new Corpo(corpo);
        Map<String, Object> d = new LinkedHashMap<>();
        if (b.tem("name")) d.put("name", b.obrigatorio("name", 2, 200));
        if (b.tem("description")) d.put("description", b.textoAparado("description"));
        if (b.tem("template")) d.put("template", b.obrigatorio("template", 2, 5000));
        if (b.tem("scheduleJson")) d.put("scheduleJson", b.valor("scheduleJson"));
        if (b.tem("rulesJson")) d.put("rulesJson", b.valor("rulesJson"));
        if (b.tem("status")) { String s = b.textoAparado("status"); if (!List.of("DRAFT", "ACTIVE", "PAUSED").contains(s)) throw ErroHttp.invalido("Status inválido."); d.put("status", s); }
        boolean listNull = corpo != null && corpo.containsKey("listId") && corpo.get("listId") == null;
        String listId = b.textoAparado("listId");
        if (listId != null && !listId.isEmpty()) {
            if (db.um("SELECT id FROM \"ProductList\" WHERE id = :p0 AND \"userId\" = :p1", listId, userId).isEmpty()) throw ErroHttp.invalido("Linha inválida.");
            d.put("listId", listId);
        } else if (listNull) {
            // Edição que liga busca sem linha: cria a linha própria, como na criação.
            Map<String, Object> rules = b.objeto("rulesJson");
            if (rules != null && Busca.temBusca(rules)) d.put("listId", linhaDaAutomacao(userId, d.containsKey("name") ? (String) d.get("name") : (String) found.get("name"), rules));
            else d.put("listId", null);
        }
        d.put("updatedAt", Instant.now());
        db.atualiza("Automation", id, d);
        return db.um("SELECT * FROM \"Automation\" WHERE id = :p0", id).orElseThrow();
    }

    /** Disparo manual é um teste: manda UM produto (sem repetir), nunca a lista inteira. */
    @PostMapping("/api/automations/{id}/generate-jobs")
    public Map<String, Object> testaEnvio(@PathVariable String id, HttpServletRequest req) {
        automacao(id, Usuario.de(req).id());
        br.ofertasdahora.ofertas.Automacoes.Resultado r = automacoes.roda(id, false, 1);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", r.jobs()); out.put("products", r.products()); out.put("skipped", r.skipped()); out.put("message", r.message());
        return out;
    }

    @DeleteMapping("/api/automations/{id}")
    public Map<String, Object> apagaAutomacao(@PathVariable String id, HttpServletRequest req) {
        automacao(id, Usuario.de(req).id());
        db.executa("DELETE FROM \"Automation\" WHERE id = :p0", id);
        return Map.of("ok", true);
    }

    // ---------- Fila, histórico e envios ----------

    @PostMapping("/api/promotions/queue")
    public ResponseEntity<Map<String, Object>> enfileira(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        String automationId = b.obrigatorio("automationId", 1, 100), channelId = b.obrigatorio("channelId", 1, 100);
        String productId = b.textoAparado("productId");
        if (db.um("SELECT id FROM \"Automation\" WHERE id = :p0 AND \"userId\" = :p1", automationId, userId).isEmpty()) throw ErroHttp.naoEncontrado("Automação inválida.");
        if (db.um("SELECT id FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1", channelId, userId).isEmpty()) throw ErroHttp.naoEncontrado("Canal inválido.");
        if (productId != null && !productId.isEmpty() && db.um("SELECT p.id FROM \"Product\" p JOIN \"AffiliateAccount\" a ON a.id = p.\"accountId\" WHERE p.id = :p0 AND a.\"userId\" = :p1", productId, userId).isEmpty()) throw ErroHttp.naoEncontrado("Produto inválido.");
        Instant quando;
        try { quando = Instant.parse(b.texto("scheduledAt")); } catch (Exception e) { throw ErroHttp.invalido("Data de envio inválida."); }
        Map<String, Object> payload = b.objeto("payload");
        if (payload == null) throw ErroHttp.invalido("Informe o conteúdo (payload).");
        Corpo p = new Corpo(payload);
        Map<String, Object> pl = new LinkedHashMap<>();
        pl.put("title", p.obrigatorio("title", 1, 500)); pl.put("text", p.obrigatorio("text", 1, 10000)); pl.put("affiliateUrl", p.url("affiliateUrl", true));
        String img = p.url("imageUrl", false); if (img != null) pl.put("imageUrl", img);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("automationId", automationId); d.put("productId", productId == null || productId.isEmpty() ? null : productId); d.put("channelId", channelId);
        d.put("scheduledAt", quando); d.put("status", "PENDING"); d.put("payloadJson", pl); d.put("createdAt", Instant.now());
        String id = db.insere("PromotionJob", d);
        return ResponseEntity.status(201).body(db.um("SELECT * FROM \"PromotionJob\" WHERE id = :p0", id).orElseThrow());
    }

    @GetMapping("/api/logs")
    public List<Map<String, Object>> historico(HttpServletRequest req) {
        return db.lista("SELECT l.* FROM \"AutomationLog\" l JOIN \"Automation\" a ON a.id = l.\"automationId\" WHERE a.\"userId\" = :p0 ORDER BY l.\"createdAt\" DESC LIMIT 200", Usuario.de(req).id());
    }

    /** Envios (um por produto × grupo): o que saiu, para onde, quando e com que resultado. */
    @GetMapping("/api/sends")
    public Map<String, Object> envios(@RequestParam(defaultValue = "7") int days, @RequestParam(required = false) String channelId, @RequestParam(required = false) String automationId,
                                      @RequestParam(required = false) String status, @RequestParam(required = false) String search, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        int d = Math.min(Math.max(days, 1), 90);
        if (status != null && !status.isEmpty() && !List.of("PENDING", "PROCESSING", "SENT", "FAILED").contains(status)) throw ErroHttp.invalido("Status inválido.");
        Map<String, Object> p = new HashMap<>();
        p.put("userId", userId); p.put("since", Instant.now().minusSeconds(d * 86400L));
        StringBuilder sql = new StringBuilder("""
                SELECT j.id, j.status, j.attempts, j."errorMessage", j."createdAt", j."sentAt", j."payloadJson",
                       p.title AS p_title, p.marketplace AS p_marketplace, p."affiliateUrl" AS p_url, p."imageUrl" AS p_image, p.price AS p_price,
                       c.id AS c_id, c.name AS c_name, a.id AS a_id, a.name AS a_name
                FROM "PromotionJob" j JOIN "Automation" a ON a.id = j."automationId" JOIN "Channel" c ON c.id = j."channelId"
                LEFT JOIN "Product" p ON p.id = j."productId"
                WHERE a."userId" = :userId AND j."createdAt" >= :since""");
        if (channelId != null && !channelId.isEmpty()) { sql.append(" AND j.\"channelId\" = :channelId"); p.put("channelId", channelId); }
        if (automationId != null && !automationId.isEmpty()) { sql.append(" AND j.\"automationId\" = :automationId"); p.put("automationId", automationId); }
        if (status != null && !status.isEmpty()) { sql.append(" AND j.status = :status"); p.put("status", status); }
        sql.append(" ORDER BY j.\"createdAt\" DESC LIMIT 1000");
        String busca = search == null ? "" : search.trim().toLowerCase();
        List<Map<String, Object>> sends = new ArrayList<>();
        for (Map<String, Object> r : db.lista(sql.toString(), p)) {
            Map<String, Object> pl = Texto.mapa(r.get("payloadJson"));
            String title = r.get("p_title") != null ? (String) r.get("p_title") : pl.get("title") != null ? String.valueOf(pl.get("title")) : "(sem título)";
            if (!busca.isEmpty() && !title.toLowerCase().contains(busca)) continue;
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", r.get("id")); s.put("status", r.get("status")); s.put("attempts", r.get("attempts")); s.put("error", r.get("errorMessage"));
            s.put("createdAt", r.get("createdAt")); s.put("sentAt", r.get("sentAt")); s.put("title", title);
            s.put("marketplace", r.get("p_marketplace"));
            s.put("price", Texto.numero(r.get("p_price")));
            s.put("imageUrl", r.get("p_image") != null ? r.get("p_image") : pl.get("imageUrl"));
            s.put("affiliateUrl", r.get("p_url") != null ? r.get("p_url") : pl.get("affiliateUrl"));
            s.put("productDeleted", r.get("p_title") == null && !String.valueOf(pl.getOrDefault("title", "")).startsWith("Cupons "));
            s.put("channel", Map.of("id", r.get("c_id"), "name", r.get("c_name")));
            s.put("automation", Map.of("id", r.get("a_id"), "name", r.get("a_name")));
            sends.add(s);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sends", sends);
        out.put("channels", db.lista("SELECT id, name FROM \"Channel\" WHERE \"userId\" = :p0 ORDER BY name", userId));
        out.put("automations", db.lista("SELECT id, name FROM \"Automation\" WHERE \"userId\" = :p0 ORDER BY name", userId));
        return out;
    }
}
