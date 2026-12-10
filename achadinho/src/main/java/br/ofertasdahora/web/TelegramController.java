package br.ofertasdahora.web;

import br.ofertasdahora.cupons.Cupons;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.ofertas.Modelo;
import br.ofertasdahora.telegram.ContatosTelegram;
import br.ofertasdahora.telegram.TelegramBot;
import br.ofertasdahora.util.Texto;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Tela Telegram (bot, canais, contatos) e "Enviar agora" da tela Capturar ofertas. */
@RestController
public class TelegramController {
    private static final String CONTA_INDISPONIVEL = "A conta pessoal do Telegram ainda não está disponível na versão nova do sistema (em Java). O bot do Telegram continua funcionando normalmente.";
    private final Db db;
    private final TelegramBot bot;
    private final ContatosTelegram contatos;
    private final Cupons cupons;

    public TelegramController(Db db, TelegramBot bot, ContatosTelegram contatos, Cupons cupons) {
        this.db = db; this.bot = bot; this.contatos = contatos; this.cupons = cupons;
    }

    private static ErroHttp ruim(Exception e) { return ErroHttp.invalido(e.getMessage() == null ? "Falha no Telegram." : e.getMessage()); }

    @GetMapping("/api/telegram")
    public Map<String, Object> tela(HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        List<Map<String, Object>> canais = new ArrayList<>();
        for (Map<String, Object> c : db.lista("SELECT id, name, destination, enabled, \"createdAt\", \"configJson\" FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'TELEGRAM' ORDER BY \"createdAt\"", userId)) {
            Map<String, Object> cfg = Texto.mapa(c.get("configJson"));
            Map<String, Object> m = new LinkedHashMap<>(c);
            m.remove("configJson");
            m.put("allAutomations", Boolean.TRUE.equals(cfg.get("allAutomations"))); m.put("chatType", cfg.get("chatType")); m.put("username", cfg.get("username"));
            canais.add(m);
        }
        List<Map<String, Object>> recentes = new ArrayList<>();
        if (!canais.isEmpty()) {
            for (Map<String, Object> j : db.lista("""
                    SELECT j.id, j.status, j."errorMessage", j."createdAt", j."sentAt", j."payloadJson", p.title AS p_title, p."imageUrl" AS p_image, p.price AS p_price,
                           c.id AS c_id, c.name AS c_name, c.destination AS c_dest
                    FROM "PromotionJob" j JOIN "Channel" c ON c.id = j."channelId" LEFT JOIN "Product" p ON p.id = j."productId"
                    WHERE j."channelId" IN (:p0) ORDER BY j."createdAt" DESC LIMIT 60""", canais.stream().map(c -> c.get("id")).toList())) {
                Map<String, Object> pl = Texto.mapa(j.get("payloadJson"));
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("id", j.get("id")); r.put("status", j.get("status")); r.put("error", j.get("errorMessage")); r.put("createdAt", j.get("createdAt")); r.put("sentAt", j.get("sentAt"));
                r.put("title", j.get("p_title") != null ? j.get("p_title") : pl.getOrDefault("title", "(sem título)"));
                r.put("imageUrl", j.get("p_image") != null ? j.get("p_image") : pl.get("imageUrl"));
                r.put("price", Texto.numero(j.get("p_price")));
                r.put("channel", Map.of("id", j.get("c_id"), "name", j.get("c_name"), "destination", j.get("c_dest")));
                r.put("link", TelegramBot.linkDoPost(String.valueOf(j.get("c_dest")), Texto.mapa(pl.get("telegram"))));
                recentes.add(r);
            }
        }
        boolean configurado = bot.configurado();
        Map<String, Object> info = null;
        if (configurado) { try { info = bot.info(); } catch (RuntimeException ignorado) { /* a tela avisa no "Testar bot" */ } }
        Map<String, Object> cfg = contatos.config();
        Map<String, Object> cts = new LinkedHashMap<>(cfg);
        cts.put("list", configurado ? contatos.contatos(Texto.str(cfg.get("inviteGroupId"))) : List.of());
        cts.put("progress", contatos.progresso());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", configurado); out.put("bot", info); out.put("contacts", cts); out.put("channels", canais); out.put("recent", recentes);
        return out;
    }

    @PostMapping("/api/telegram/test")
    public Map<String, Object> testa(@RequestBody(required = false) Map<String, Object> corpo) {
        String d = new Corpo(corpo).textoAparado("destination");
        try {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("bot", bot.info());
            r.put("chat", d == null || d.isEmpty() ? null : bot.chatInfo(TelegramBot.normalizaChat(d)));
            return r;
        } catch (RuntimeException e) { throw ruim(e); }
    }

    @PostMapping("/api/telegram/discover")
    public Map<String, Object> descobre(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        try { bot.leAtualizacoes(); return Map.of("chats", bot.conhecidos()); } catch (RuntimeException e) { throw ruim(e); }
    }

    @PatchMapping("/api/telegram/contacts/settings")
    public Map<String, Object> configContatos(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin(); // configuração global do bot
        Corpo b = new Corpo(corpo);
        Map<String, Object> patch = new LinkedHashMap<>();
        if (b.tem("autoInvite")) patch.put("autoInvite", b.booleano("autoInvite"));
        if (corpo != null && corpo.containsKey("inviteGroupId")) {
            String g = b.textoAparado("inviteGroupId");
            if (g != null && !g.isEmpty()) {
                Map<String, Object> c = db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1 AND type = 'TELEGRAM'", g, Usuario.de(req).id()).orElse(null);
                if (c == null || "private".equals(Texto.mapa(c.get("configJson")).get("chatType"))) throw ErroHttp.invalido("Escolha um grupo ou canal do Telegram cadastrado.");
            }
            patch.put("inviteGroupId", g == null || g.isEmpty() ? null : g);
        }
        return contatos.salvaConfig(patch);
    }

    @PostMapping("/api/telegram/contacts/invite")
    public Map<String, Object> convida(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String g = b.obrigatorio("groupId", 1, 100);
        List<String> ids = new ArrayList<>();
        for (Object o : Texto.lista(b.valor("contactIds"))) { Double d = Texto.numero(o); ids.add(d != null ? String.valueOf(d.longValue()) : String.valueOf(o)); }
        try { return contatos.convidaEmLote(Usuario.de(req).id(), g, ids, Boolean.TRUE.equals(b.booleano("again"))); }
        catch (RuntimeException e) { throw ruim(e); }
    }

    /** Cadastra um canal/grupo depois de conferir que o bot consegue falar nele. Contato não vira destino de oferta. */
    @PostMapping("/api/telegram/channels")
    public ResponseEntity<Map<String, Object>> cadastra(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        String destino;
        try { destino = TelegramBot.normalizaChat(b.obrigatorio("destination", 2, 200)); } catch (IllegalArgumentException e) { throw ErroHttp.invalido(e.getMessage()); }
        Map<String, Object> info;
        try { info = bot.chatInfo(destino); } catch (RuntimeException e) { throw ruim(e); }
        if ("private".equals(info.get("type"))) throw ErroHttp.invalido("\"" + info.get("title") + "\" é um contato, não um grupo. As ofertas só saem em grupos e canais; use o quadro Contatos para mandar o convite do grupo.");
        long chatId = ((Number) info.get("id")).longValue();
        String dest = info.get("username") != null ? "@" + info.get("username") : String.valueOf(chatId);
        Map<String, Object> dup = db.um("SELECT name FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'TELEGRAM' AND destination IN (:p1)", userId, List.of(dest, destino, String.valueOf(chatId))).orElse(null);
        if (dup != null) throw ErroHttp.conflito("Esse canal já está cadastrado como \"" + dup.get("name") + "\".");
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("chatId", chatId); cfg.put("chatType", info.get("type")); cfg.put("username", info.get("username")); cfg.put("allAutomations", true);
        String nome = b.opcional("name", 1, 80);
        String id = db.insere("Channel", Map.of("userId", userId, "type", "TELEGRAM", "name", nome != null ? nome : String.valueOf(info.get("title")), "destination", dest, "enabled", true, "configJson", cfg, "createdAt", Instant.now()));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("channel", db.um("SELECT * FROM \"Channel\" WHERE id = :p0", id).orElseThrow()); r.put("info", info);
        r.put("warning", Boolean.TRUE.equals(info.get("canPost")) ? null : "O bot ainda não é administrador desse canal: coloque-o como administrador com permissão de publicar, senão os envios falham.");
        return ResponseEntity.status(201).body(r);
    }

    /** "Automático": recebe as ofertas de todas as automações (e o listão de cupons). */
    @PatchMapping("/api/telegram/channels/{id}")
    public Map<String, Object> automatico(@PathVariable String id, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Map<String, Object> c = db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1 AND type = 'TELEGRAM'", id, Usuario.de(req).id()).orElseThrow(() -> ErroHttp.naoEncontrado("Canal não encontrado."));
        Boolean v = new Corpo(corpo).booleano("allAutomations");
        if (v == null) throw ErroHttp.invalido("Informe allAutomations.");
        Map<String, Object> cfg = new LinkedHashMap<>(Texto.mapa(c.get("configJson")));
        cfg.put("allAutomations", v);
        db.atualiza("Channel", id, Map.of("configJson", cfg));
        return Map.of("ok", true, "allAutomations", v);
    }

    @PostMapping("/api/telegram/channels/{id}/test")
    public Map<String, Object> testaCanal(@PathVariable String id, HttpServletRequest req) {
        Map<String, Object> c = db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1 AND type = 'TELEGRAM'", id, Usuario.de(req).id()).orElseThrow(() -> ErroHttp.naoEncontrado("Canal não encontrado."));
        try {
            Map<String, Object> r = bot.enviaOferta(String.valueOf(c.get("destination")), "✅ *Teste do Robô de Ofertas 2.0*\nAs promoções vão chegar aqui em \"" + c.get("name") + "\".", null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true); out.put("link", TelegramBot.linkDoPost(String.valueOf(c.get("destination")), r));
            return out;
        } catch (Exception e) { throw ruim(e); }
    }

    /** Envios manuais (Capturar ofertas, Telegram) ficam agrupados numa automação fixa por usuário. */
    private String automacaoManual(String userId) {
        return db.um("SELECT id FROM \"Automation\" WHERE \"userId\" = :p0 AND name = 'Envio manual'", userId).map(r -> (String) r.get("id"))
                .orElseGet(() -> db.insere("Automation", Map.of("userId", userId, "name", "Envio manual", "description", "Envios feitos pelas telas Capturar ofertas e Telegram",
                        "template", Modelo.padrao(), "status", "ACTIVE", "createdAt", Instant.now(), "updatedAt", Instant.now())));
    }

    /** Mensagem avulsa (texto livre, foto opcional) para os canais do Telegram escolhidos, pela fila. */
    @PostMapping("/api/telegram/message")
    public ResponseEntity<Map<String, Object>> mensagem(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        List<String> ids = b.listaTexto("channelIds");
        if (ids.isEmpty()) throw ErroHttp.invalido("Escolha ao menos um canal.");
        String texto = b.obrigatorio("text", 1, 4000);
        String img = b.textoAparado("imageUrl");
        if (img != null && img.isEmpty()) img = null;
        if (img != null && !img.matches("(?i)^https?://\\S+$")) throw ErroHttp.invalido("Use um link de foto que comece com http:// ou https://.");
        List<Map<String, Object>> canais = db.lista("SELECT id FROM \"Channel\" WHERE id IN (:p0) AND \"userId\" = :p1 AND type = 'TELEGRAM' AND enabled", ids, userId);
        if (canais.isEmpty()) throw ErroHttp.invalido("Nenhum canal do Telegram ativo selecionado.");
        String auto = automacaoManual(userId);
        for (Map<String, Object> c : canais) {
            Map<String, Object> pl = new LinkedHashMap<>();
            pl.put("title", Texto.corta(texto.split("\n")[0], 80)); pl.put("text", texto); pl.put("affiliateUrl", "");
            if (img != null) pl.put("imageUrl", img);
            db.insere("PromotionJob", Map.of("automationId", auto, "channelId", c.get("id"), "scheduledAt", Instant.now(), "status", "PENDING", "payloadJson", pl, "createdAt", Instant.now()));
        }
        return ResponseEntity.status(201).body(Map.of("count", canais.size()));
    }

    /** Envio imediato de produtos para canais escolhidos (tela Capturar ofertas). */
    @PostMapping("/api/offers/send-now")
    public ResponseEntity<Map<String, Object>> enviaAgora(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Corpo b = new Corpo(corpo);
        List<String> pids = b.listaTexto("productIds"), cids = b.listaTexto("channelIds");
        if (pids.isEmpty() || cids.isEmpty()) throw ErroHttp.invalido("Escolha produtos e canais.");
        List<Map<String, Object>> produtos = db.lista("SELECT p.* FROM \"Product\" p JOIN \"AffiliateAccount\" a ON a.id = p.\"accountId\" WHERE p.id IN (:p0) AND a.\"userId\" = :p1", pids, userId);
        List<Map<String, Object>> canais = db.lista("SELECT id FROM \"Channel\" WHERE id IN (:p0) AND \"userId\" = :p1 AND enabled", cids, userId);
        if (produtos.isEmpty()) throw ErroHttp.invalido("Nenhum produto válido.");
        if (canais.isEmpty()) throw ErroHttp.invalido("Nenhum canal ativo selecionado.");
        String auto = automacaoManual(userId);
        String template = b.textoAparado("template");
        if (template == null || template.isEmpty()) template = Modelo.padrao();
        Boolean dePor = b.booleano("fromTo");
        if (dePor != null) template = alternaPrecoAntigo(template, dePor);
        List<Map<String, Object>> cps = cupons.paraProdutos(userId);
        int n = 0;
        for (Map<String, Object> p : produtos) {
            Modelo.Produto mp = new Modelo.Produto();
            mp.title = Texto.str(p.get("title")); mp.price = Texto.numero(p.get("price")); mp.oldPrice = Texto.numero(p.get("oldPrice"));
            Double dp = Texto.positivo(p.get("discountPercent")); mp.discountPercent = dp == null ? null : dp.intValue();
            mp.couponText = p.get("couponText") != null ? Texto.str(p.get("couponText")) : Cupons.escolhe(cps, Texto.str(p.get("marketplace")), mp.price);
            mp.affiliateUrl = Texto.str(p.get("affiliateUrl"));
            String text = Modelo.renderiza(template, mp);
            for (Map<String, Object> c : canais) {
                Map<String, Object> pl = new LinkedHashMap<>();
                pl.put("title", p.get("title")); pl.put("text", text); pl.put("affiliateUrl", p.get("affiliateUrl")); pl.put("imageUrl", p.get("imageUrl"));
                db.insere("PromotionJob", Map.of("automationId", auto, "productId", p.get("id"), "channelId", c.get("id"), "scheduledAt", Instant.now(), "status", "PENDING", "payloadJson", pl, "createdAt", Instant.now()));
                n++;
            }
        }
        return ResponseEntity.status(201).body(Map.of("count", n));
    }

    /** Liga/desliga a linha do preço antigo ("DE R$ X") num modelo qualquer. */
    static String alternaPrecoAntigo(String t, boolean liga) {
        boolean tem = t.contains("{{oldPrice}}") || t.contains("{{fromTo}}");
        if (liga) {
            if (tem) return t;
            if (t.matches("(?s).*\\{\\{price\\}\\}.*")) return t.replaceFirst("(?m)^(.*\\{\\{price\\}\\}.*)$", "💰 *DE* ~{{oldPrice}}~\n$1");
            return t.replace("{{title}}", "{{title}}\n\n💰 *DE* ~{{oldPrice}}~");
        }
        String semAntigo = String.join("\n", t.lines().filter(l -> !l.contains("{{oldPrice}}")).toList());
        return semAntigo.replaceFirst("(?m)^.*\\{\\{fromTo\\}\\}.*$", "🔥 *POR APENAS {{price}}*");
    }

    // ---------- Conta pessoal do Telegram: ainda não disponível em Java ----------

    @GetMapping("/api/telegram/account")
    public Map<String, Object> conta(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("status", "error"); a.put("phone", null); a.put("me", null); a.put("error", CONTA_INDISPONIVEL); a.put("hasApi", false);
        return Map.of("account", a, "copy", Map.of("jobs", List.of(), "addedToday", 0));
    }

    @RequestMapping(value = {"/api/telegram/account/login", "/api/telegram/account/code", "/api/telegram/account/logout", "/api/telegram/account/groups",
            "/api/telegram/account/copy", "/api/telegram/account/copy/stop", "/api/telegram/account/copy/settings", "/api/telegram/account/copy/resume", "/api/telegram/account/copy/{to}"})
    public Map<String, Object> contaIndisponivel() {
        throw ErroHttp.invalido(CONTA_INDISPONIVEL);
    }
}
