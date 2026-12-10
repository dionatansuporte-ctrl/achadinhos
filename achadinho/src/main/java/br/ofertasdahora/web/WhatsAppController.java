package br.ofertasdahora.web;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.WhatsApp;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Tela Canais (WhatsApp): números, QR code, nome do perfil, grupos, canais do WhatsApp, membros e convite. */
@RestController
public class WhatsAppController {
    private static final String SESSAO = "^(principal|n\\d{1,3}|descartavel)$";
    private final WhatsApp wa;
    private final Db db;

    public WhatsAppController(WhatsApp wa, Db db) {
        this.wa = wa;
        this.db = db;
    }

    private static String sessao(Map<String, Object> corpo) {
        String s = new Corpo(corpo).textoAparado("session");
        if (s == null || s.isEmpty()) return WhatsApp.PRINCIPAL;
        if (!s.matches(SESSAO)) throw ErroHttp.invalido("Número inválido.");
        return s;
    }

    private static ErroHttp conflito(Exception e) { return new ErroHttp(409, e.getMessage() == null ? "Falha no WhatsApp." : e.getMessage()); }

    /** O QR só vai para quem pode gerenciar usuários. */
    @GetMapping("/api/whatsapp/status")
    public Map<String, Object> status(HttpServletRequest req) {
        boolean admin = Usuario.de(req).admin();
        List<Map<String, Object>> l = new ArrayList<>();
        for (Map<String, Object> s : wa.estados()) { Map<String, Object> m = new LinkedHashMap<>(s); if (!admin) m.put("qr", null); l.add(m); }
        return Map.of("sessions", l);
    }

    @PostMapping("/api/whatsapp/connect")
    public Map<String, Object> conecta(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        String id = sessao(corpo);
        wa.conecta(id);
        return wa.estado(id); // o QR leva alguns segundos; a tela consulta /status até aparecer
    }

    @PostMapping("/api/whatsapp/sessions")
    public ResponseEntity<Map<String, Object>> novo(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        try { return ResponseEntity.status(201).body(wa.estado(wa.novoNumero())); }
        catch (IllegalStateException e) { throw conflito(e); }
    }

    /** Nome que aparece nos grupos no lugar do número. Até 25 letras (limite do WhatsApp). */
    @PostMapping("/api/whatsapp/profile-name")
    public Map<String, Object> nome(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        String id = sessao(corpo);
        String nome = new Corpo(corpo).textoAparado("name");
        if (nome == null || nome.isEmpty()) throw ErroHttp.invalido("Escreva o nome.");
        if (nome.length() > 25) throw ErroHttp.invalido("O WhatsApp aceita até 25 letras no nome.");
        if (!wa.existe(id)) throw ErroHttp.naoEncontrado("Esse número não está mais na lista.");
        try { wa.defineNome(id, nome); }
        catch (Exception e) { throw new ErroHttp(409, "Desculpe, o WhatsApp não aceitou o nome agora: " + e.getMessage() + ". Tente de novo daqui a pouco."); }
        return wa.estado(id);
    }

    @PostMapping("/api/whatsapp/logout")
    public Map<String, Object> sai(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        wa.sai(sessao(corpo));
        return Map.of("ok", true);
    }

    @GetMapping("/api/whatsapp/groups")
    public List<WhatsApp.Grupo> grupos() {
        try { return wa.grupos(); } catch (IllegalStateException e) { throw conflito(e); }
    }

    @GetMapping("/api/whatsapp/groups/{id}/members")
    public Map<String, Object> membros(@PathVariable String id, @RequestParam(required = false) String session, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        if (session != null && !session.matches(SESSAO)) throw ErroHttp.invalido("Número inválido.");
        try { return wa.membros(id, session); } catch (Exception e) { throw conflito(e); }
    }

    @GetMapping("/api/whatsapp/groups/{id}/invite")
    public Map<String, Object> convite(@PathVariable String id, @RequestParam(required = false) String session, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        if (session != null && !session.matches(SESSAO)) throw ErroHttp.invalido("Número inválido.");
        try { return Map.of("link", wa.linkConvite(id, session)); } catch (Exception e) { throw conflito(e); }
    }

    // ---------- Canais do WhatsApp (seguidores, ...@newsletter) ----------

    private static Map<String, Object> camposCanal(WhatsApp.Canal ch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("waChannel", true); m.put("invite", ch.invite()); m.put("followers", ch.followers()); m.put("role", ch.role()); m.put("session", ch.session()); m.put("checkedAt", System.currentTimeMillis());
        return m;
    }

    @GetMapping("/api/whatsapp/news-channels")
    public List<Map<String, Object>> canais(HttpServletRequest req) {
        return db.lista("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination LIKE '%@newsletter' ORDER BY \"createdAt\" DESC", Usuario.de(req).id());
    }

    private static String link(Map<String, Object> corpo) {
        String l = new Corpo(corpo).textoAparado("link");
        if (l == null || l.length() < 5 || l.length() > 500) throw ErroHttp.invalido("Cole o link do canal.");
        return l;
    }

    @PostMapping("/api/whatsapp/news-channels/lookup")
    public WhatsApp.Canal procuraCanal(@RequestBody(required = false) Map<String, Object> corpo) {
        try { return wa.canal(link(corpo)); } catch (ErroHttp e) { throw e; } catch (Exception e) { throw conflito(e); }
    }

    @PostMapping("/api/whatsapp/news-channels")
    public ResponseEntity<Map<String, Object>> cadastraCanal(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        u.exigeAdmin();
        WhatsApp.Canal ch;
        try { ch = wa.canal(link(corpo)); } catch (ErroHttp e) { throw e; } catch (Exception e) { throw conflito(e); }
        if (!ch.canPost()) throw new ErroHttp(409, "Encontrei o canal \"" + ch.name() + "\", mas nenhum número conectado é dono ou administrador dele, então o robô não consegue publicar. Conecte em Canais o número dono do canal, ou adicione o número do robô como administrador do canal (no canal: nome do canal → Administradores → Convidar).");
        Map<String, Object> have = db.um("SELECT * FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination = :p1", u.id(), ch.id()).orElse(null);
        Map<String, Object> cfg = new LinkedHashMap<>(have == null ? Map.of() : Texto.mapa(have.get("configJson")));
        cfg.putAll(camposCanal(ch));
        String id;
        if (have != null) { id = (String) have.get("id"); db.atualiza("Channel", id, Map.of("enabled", true, "name", ch.name(), "configJson", cfg)); }
        else id = db.insere("Channel", Map.of("userId", u.id(), "type", "WHATSAPP_GROUP", "name", ch.name(), "destination", ch.id(), "enabled", true, "configJson", cfg, "createdAt", Instant.now()));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("channel", db.um("SELECT * FROM \"Channel\" WHERE id = :p0", id).orElseThrow()); r.put("info", ch); r.put("created", have == null);
        return ResponseEntity.status(have == null ? 201 : 200).body(r);
    }

    /** Confere de novo o canal (seguidores, quem publica) e manda uma mensagem de teste. */
    @PostMapping("/api/whatsapp/news-channels/{id}/test")
    public Map<String, Object> testaCanal(@PathVariable String id, HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        u.exigeAdmin();
        Map<String, Object> c = db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1 AND destination LIKE '%@newsletter'", id, u.id()).orElseThrow(() -> ErroHttp.naoEncontrado("Canal não encontrado."));
        try {
            WhatsApp.Canal ch = wa.canal((String) c.get("destination"));
            Map<String, Object> cfg = new LinkedHashMap<>(Texto.mapa(c.get("configJson")));
            cfg.putAll(camposCanal(ch));
            db.atualiza("Channel", id, Map.of("name", ch.name(), "configJson", cfg));
            if (!ch.canPost()) throw new ErroHttp(409, "Nenhum número conectado é dono ou administrador deste canal agora, então não deu para publicar.");
            wa.enviaTexto((String) c.get("destination"), "✅ Teste do Robô de Ofertas 2.0: este canal está pronto para receber as ofertas!", null, ch.session());
            return Map.of("ok", true, "info", ch);
        } catch (ErroHttp e) { throw e; }
        catch (Exception e) { throw new ErroHttp(409, "Desculpe, o teste não saiu: " + e.getMessage()); }
    }
}
