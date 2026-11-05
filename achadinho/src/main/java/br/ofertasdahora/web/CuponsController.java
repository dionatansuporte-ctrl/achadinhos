package br.ofertasdahora.web;

import br.ofertasdahora.cupons.Cupons;
import br.ofertasdahora.cupons.ImportacaoCupons;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.lojas.Lojas;
import br.ofertasdahora.util.Texto;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Tela Cupons: cadastro, colar lista, agenda do listão por loja, importação do Telegram e envio. */
@RestController
public class CuponsController {
    private final Db db;
    private final Cupons cupons;
    private final ImportacaoCupons importacao;

    public CuponsController(Db db, Cupons cupons, ImportacaoCupons importacao) {
        this.db = db; this.cupons = cupons; this.importacao = importacao;
    }

    private static String loja(String m) {
        if (!Lojas.valida(m)) throw ErroHttp.invalido("Loja inválida.");
        return m;
    }

    private Map<String, Object> cupom(String id, String userId) {
        return db.um("SELECT * FROM \"Coupon\" WHERE id = :p0 AND \"userId\" = :p1", id, userId).orElseThrow(() -> ErroHttp.naoEncontrado("Cupom não encontrado."));
    }

    private static String codigo(Corpo b) {
        String c = b.textoAparado("code");
        if (c == null || c.length() < 3 || c.length() > 40) throw ErroHttp.invalido("O código deve ter de 3 a 40 caracteres.");
        return c.toUpperCase();
    }

    @GetMapping("/api/coupons")
    public Map<String, Object> lista(HttpServletRequest req) { return cupons.painel(Usuario.de(req).id()); }

    @PostMapping("/api/coupons")
    public ResponseEntity<Map<String, Object>> cria(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("userId", Usuario.de(req).id()); d.put("marketplace", loja(b.textoAparado("marketplace"))); d.put("code", codigo(b));
        d.put("description", b.opcional("description", 0, 200)); d.put("minPrice", b.preco("minPrice")); d.put("validUntil", Cupons.validade(b.texto("validUntil")));
        d.put("inProducts", Boolean.TRUE.equals(b.booleano("inProducts"))); d.put("enabled", b.booleano("enabled") == null || b.booleano("enabled"));
        d.put("source", "MANUAL"); d.put("createdAt", Instant.now()); d.put("updatedAt", Instant.now());
        String id = db.insere("Coupon", d);
        return ResponseEntity.status(201).body(Cupons.visao(db.um("SELECT * FROM \"Coupon\" WHERE id = :p0", id).orElseThrow()));
    }

    /** Lê cupons de um texto colado sem salvar. */
    @PostMapping("/api/coupons/parse")
    public Map<String, Object> le(@RequestBody(required = false) Map<String, Object> corpo) {
        String t = new Corpo(corpo).texto("text");
        if (t == null || t.length() < 3 || t.length() > 20000) throw ErroHttp.invalido("Cole o texto com os cupons.");
        return ImportacaoCupons.leTexto(t);
    }

    /** Salva vários de uma vez. Código repetido na mesma loja é ignorado. */
    @PostMapping("/api/coupons/bulk")
    public ResponseEntity<Map<String, Object>> varios(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        String m = loja(b.textoAparado("marketplace"));
        Instant validUntil = Cupons.validade(b.texto("validUntil"));
        boolean inProducts = Boolean.TRUE.equals(b.booleano("inProducts"));
        List<Object> items = Texto.lista(b.valor("items"));
        if (items.isEmpty() || items.size() > 100) throw ErroHttp.invalido("Informe de 1 a 100 cupons.");
        Set<String> existing = new HashSet<>();
        for (Map<String, Object> c : db.lista("SELECT code FROM \"Coupon\" WHERE \"userId\" = :p0 AND marketplace = :p1", userId, m)) existing.add((String) c.get("code"));
        int count = 0;
        for (Object o : items) {
            Corpo it = new Corpo(Texto.mapa(o));
            String code = codigo(it);
            if (!existing.add(code)) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("userId", userId); d.put("marketplace", m); d.put("code", code); d.put("description", it.opcional("description", 0, 200)); d.put("minPrice", it.preco("minPrice"));
            d.put("validUntil", validUntil); d.put("inProducts", inProducts); d.put("enabled", true); d.put("source", "MANUAL"); d.put("createdAt", Instant.now()); d.put("updatedAt", Instant.now());
            db.insere("Coupon", d);
            count++;
        }
        return ResponseEntity.status(201).body(Map.of("count", count, "skipped", items.size() - count));
    }

    @PatchMapping("/api/coupons/{id}")
    public Map<String, Object> altera(@PathVariable String id, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        cupom(id, Usuario.de(req).id());
        Corpo b = new Corpo(corpo);
        Map<String, Object> d = new LinkedHashMap<>();
        if (b.tem("marketplace")) d.put("marketplace", loja(b.textoAparado("marketplace")));
        if (b.tem("inProducts")) d.put("inProducts", b.booleano("inProducts"));
        if (b.tem("enabled")) d.put("enabled", b.booleano("enabled"));
        if (b.tem("code")) d.put("code", codigo(b));
        if (corpo != null && corpo.containsKey("description")) d.put("description", b.opcional("description", 0, 200));
        if (corpo != null && corpo.containsKey("minPrice")) d.put("minPrice", b.preco("minPrice"));
        if (corpo != null && corpo.containsKey("validUntil")) d.put("validUntil", Cupons.validade(b.texto("validUntil")));
        d.put("updatedAt", Instant.now());
        db.atualiza("Coupon", id, d);
        return Cupons.visao(db.um("SELECT * FROM \"Coupon\" WHERE id = :p0", id).orElseThrow());
    }

    @DeleteMapping("/api/coupons/{id}")
    public Map<String, Object> apaga(@PathVariable String id, HttpServletRequest req) {
        cupom(id, Usuario.de(req).id());
        db.executa("DELETE FROM \"Coupon\" WHERE id = :p0", id);
        return Map.of("ok", true);
    }

    /** Agenda do listão por loja (intervalo, janela, grupos, link do usuário, canal do Telegram). */
    @PutMapping("/api/coupons/schedule/{marketplace}")
    public Map<String, Object> agenda(@PathVariable String marketplace, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Map<String, Object> sch = cupons.agenda(userId, loja(marketplace));
        Corpo b = new Corpo(corpo);
        Map<String, Object> d = new LinkedHashMap<>();
        if (b.tem("enabled")) d.put("enabled", b.booleano("enabled"));
        Integer every = b.inteiro("everyMinutes");
        if (every != null) { if (every < 0 || every > 1440) throw ErroHttp.invalido("Intervalo inválido."); d.put("everyMinutes", every); }
        for (String k : List.of("startTime", "endTime")) if (b.tem(k)) { String v = b.textoAparado(k); if (!v.matches("\\d{2}:\\d{2}")) throw ErroHttp.invalido("Horário inválido (use HH:MM)."); d.put(k, v); }
        if (b.tem("channelIds")) d.put("channelIds", b.listaTexto("channelIds"));
        if (corpo != null && corpo.containsKey("link")) { String l = b.textoAparado("link"); if (l != null && !l.isEmpty() && !l.matches("(?i)^https?://\\S+$")) throw ErroHttp.invalido("Link inválido."); d.put("link", l == null || l.isEmpty() ? null : l); }
        if (corpo != null && corpo.containsKey("telegramChannel")) { String t = b.textoAparado("telegramChannel"); d.put("telegramChannel", t == null || t.isEmpty() ? null : t.replaceFirst("^@", "")); }
        d.put("updatedAt", Instant.now());
        db.atualiza("CouponSchedule", (String) sch.get("id"), d);
        return cupons.painel(userId);
    }

    @PostMapping("/api/coupons/import-telegram/{marketplace}")
    public Map<String, Object> importaTelegram(@PathVariable String marketplace, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Map<String, Object> sch = cupons.agenda(userId, loja(marketplace));
        String channel = new Corpo(corpo).textoAparado("channel");
        if (channel == null || channel.isEmpty()) channel = Texto.str(sch.get("telegramChannel"));
        if (channel == null || channel.isBlank()) throw ErroHttp.invalido("Informe o canal público do Telegram (ex.: melicupons).");
        Map<String, Object> r = new LinkedHashMap<>(importacao.importa(userId, marketplace, channel));
        r.putAll(cupons.painel(userId));
        return r;
    }

    @PostMapping("/api/coupons/send/{marketplace}")
    public Map<String, Object> envia(@PathVariable String marketplace, HttpServletRequest req) {
        Map<String, Object> sch = cupons.agenda(Usuario.de(req).id(), loja(marketplace));
        return Map.of("count", cupons.enviaListao(sch, true));
    }
}
