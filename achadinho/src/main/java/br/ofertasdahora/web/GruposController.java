package br.ofertasdahora.web;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.grupos.*;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.WhatsApp;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Grupos do WhatsApp: ligar/pausar envio, quadro de entradas, proteção, link principal e importação de contatos. */
@RestController
public class GruposController {
    private static final String SESSAO = "^(principal|n\\d{1,3}|descartavel)$";
    private final WhatsApp wa;
    private final Db db;
    private final Crescimento crescimento;
    private final Protecao protecao;
    private final LinkPrincipal linkPrincipal;
    private final Importacao importacao;

    public GruposController(WhatsApp wa, Db db, Crescimento crescimento, Protecao protecao, LinkPrincipal linkPrincipal, Importacao importacao) {
        this.wa = wa; this.db = db; this.crescimento = crescimento; this.protecao = protecao; this.linkPrincipal = linkPrincipal; this.importacao = importacao;
    }

    private static ErroHttp conflito(Exception e) { return new ErroHttp(409, e.getMessage() == null ? "Falha no WhatsApp." : e.getMessage()); }

    private static List<Map<String, Object>> grupos(Corpo b) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Texto.lista(b.valor("groups"))) { Map<String, Object> g = Texto.mapa(o); if (g.get("id") != null) out.add(g); }
        if (out.isEmpty()) throw ErroHttp.invalido("Escolha ao menos um grupo.");
        return out;
    }

    // ---------- ligar / pausar envio nos grupos ----------

    @PostMapping("/api/whatsapp/channels")
    public ResponseEntity<Map<String, Object>> liga(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String userId = Usuario.de(req).id();
        Map<String, Map<String, Object>> have = new HashMap<>();
        for (Map<String, Object> c : db.lista("SELECT id, destination, enabled FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP'", userId)) have.put((String) c.get("destination"), c);
        int created = 0; List<String> resume = new ArrayList<>();
        List<Map<String, Object>> gs = grupos(new Corpo(corpo));
        for (Map<String, Object> g : gs) {
            Map<String, Object> c = have.get(String.valueOf(g.get("id")));
            if (c == null) { db.insere("Channel", Map.of("userId", userId, "type", "WHATSAPP_GROUP", "name", String.valueOf(g.getOrDefault("name", g.get("id"))), "destination", String.valueOf(g.get("id")), "enabled", true, "createdAt", Instant.now())); created++; }
            else if (!Boolean.TRUE.equals(c.get("enabled"))) resume.add((String) c.get("id"));
        }
        if (!resume.isEmpty()) db.executa("UPDATE \"Channel\" SET enabled = true WHERE id IN (:p0)", resume);
        return ResponseEntity.status(201).body(Map.of("created", created, "resumed", resume.size(), "skipped", gs.size() - created - resume.size()));
    }

    @PostMapping("/api/whatsapp/channels/pause")
    public Map<String, Object> pausa(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        List<String> ids = new Corpo(corpo).listaTexto("groupIds");
        if (ids.isEmpty()) throw ErroHttp.invalido("Escolha ao menos um grupo.");
        int n = db.executa("UPDATE \"Channel\" SET enabled = false WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination IN (:p1) AND enabled", Usuario.de(req).id(), ids);
        return Map.of("paused", n);
    }

    // ---------- quadro de entradas ----------

    @GetMapping("/api/whatsapp/groups/growth")
    public Map<String, Object> entradas(@RequestParam(defaultValue = "7d") String period, @RequestParam(required = false) String groupId, HttpServletRequest req) {
        String p = Crescimento.PERIODOS.containsKey(period) ? period : "7d";
        // Só os grupos do usuário (pedido em 2026-12-06): cadastrados como canal no sistema ou em que um dos números
        // dele é administrador. Grupos de outras pessoas, em que o número só participa, ficam de fora.
        Set<String> meus = new HashSet<>();
        for (Map<String, Object> c : db.lista("SELECT destination FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination LIKE '%@g.us'", Usuario.de(req).id()))
            meus.add(String.valueOf(c.get("destination")));
        Map<String, String> nomes = new LinkedHashMap<>();
        if (wa.algumConectado()) {
            try {
                for (WhatsApp.Grupo g : wa.grupos()) {
                    if (!g.admins().isEmpty()) meus.add(g.id());
                    if (meus.contains(g.id())) nomes.put(g.id(), g.name());
                }
            } catch (RuntimeException ignorado) { }
        }
        return crescimento.quadro(p, groupId == null || groupId.isBlank() ? null : groupId, nomes, meus);
    }

    // ---------- proteção ----------

    @GetMapping("/api/whatsapp/groups/guard")
    public Map<String, Object> protecao() { return protecao.quadro(); }

    @PutMapping("/api/whatsapp/groups/guard")
    public Map<String, Object> salvaProtecao(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        if (b.booleano("enabled") == null) throw ErroHttp.invalido("Informe se a proteção está ligada.");
        List<String> ddi = b.listaTexto("allowedDdi"), bl = b.listaTexto("blocked");
        if (ddi.size() > 50 || bl.size() > 2000) throw ErroHttp.invalido("Listas grandes demais.");
        try { protecao.salva(b.booleano("enabled"), Boolean.TRUE.equals(b.booleano("sweep")), ddi, bl); }
        catch (IllegalStateException e) { throw ErroHttp.invalido(e.getMessage()); }
        return protecao.quadro();
    }

    @PostMapping("/api/whatsapp/groups/guard/scan")
    public Map<String, Object> varre(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        String g = b.textoAparado("groupId");
        try { return protecao.varre(g == null || g.isEmpty() ? null : g, Boolean.TRUE.equals(b.booleano("remove"))); }
        catch (RuntimeException e) { throw conflito(e); }
    }

    @PostMapping("/api/whatsapp/groups/guard/remove")
    public Map<String, Object> removeUm(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        String reason = b.textoAparado("reason");
        if (reason == null || reason.isEmpty()) reason = "NUMBER";
        if (!List.of("FOREIGN", "PREFIX", "NUMBER").contains(reason)) throw ErroHttp.invalido("Motivo inválido.");
        try { return protecao.removeUm(b.obrigatorio("groupId", 1, 100), b.obrigatorio("member", 1, 100), reason); }
        catch (Exception e) { throw conflito(e); }
    }

    // ---------- link principal ----------

    @PostMapping("/api/channels/main-link")
    public Map<String, Object> aplicaTodos(HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        u.exigeAdmin();
        return Map.of("results", linkPrincipal.aplica(u.id(), null));
    }

    @GetMapping("/api/channels/main-link/status")
    public Map<String, Object> quadroLink(HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        u.exigeAdmin();
        List<WhatsApp.Grupo> gs = List.of();
        try { gs = wa.grupos(); } catch (RuntimeException ignorado) { /* WhatsApp fora: mostra só os cadastrados */ }
        return linkPrincipal.quadro(u.id(), gs);
    }

    @PostMapping("/api/channels/main-link/add")
    public Map<String, Object> cadastraEAplica(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        u.exigeAdmin();
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> g : grupos(new Corpo(corpo))) {
            String gid = String.valueOf(g.get("id"));
            Map<String, Object> c = db.um("SELECT id, enabled FROM \"Channel\" WHERE \"userId\" = :p0 AND type = 'WHATSAPP_GROUP' AND destination = :p1", u.id(), gid).orElse(null);
            String id = c != null ? (String) c.get("id") : db.insere("Channel", Map.of("userId", u.id(), "type", "WHATSAPP_GROUP", "name", String.valueOf(g.getOrDefault("name", gid)), "destination", gid, "enabled", true, "createdAt", Instant.now()));
            if (c != null && !Boolean.TRUE.equals(c.get("enabled"))) db.executa("UPDATE \"Channel\" SET enabled = true WHERE id = :p0", id);
            ids.add(id);
        }
        return Map.of("results", linkPrincipal.aplica(u.id(), ids));
    }

    @PostMapping("/api/channels/{id}/main-link")
    public ResponseEntity<Map<String, Object>> aplicaUm(@PathVariable String id, HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        u.exigeAdmin();
        List<Map<String, Object>> r = linkPrincipal.aplica(u.id(), List.of(id));
        if (r.isEmpty()) throw ErroHttp.naoEncontrado("Grupo não encontrado.");
        Map<String, Object> x = new LinkedHashMap<>(r.get(0));
        if (!Boolean.TRUE.equals(x.get("ok"))) x.put("error", x.get("message"));
        return ResponseEntity.status(Boolean.TRUE.equals(x.get("ok")) ? 200 : 409).body(x);
    }

    // ---------- importação de contatos ----------

    private Map<String, Object> exige(java.util.function.Supplier<Map<String, Object>> f) {
        try { return f.get(); }
        catch (NoSuchElementException e) { throw ErroHttp.naoEncontrado(e.getMessage()); }
        catch (IllegalArgumentException e) { throw ErroHttp.invalido(e.getMessage()); }
        catch (IllegalStateException e) { throw new ErroHttp(409, e.getMessage()); }
    }

    private static int faixa(Integer v, int min, int max, int padrao, String campo) {
        if (v == null) return padrao;
        if (v < min || v > max) throw ErroHttp.invalido(campo + " deve ficar entre " + min + " e " + max + ".");
        return v;
    }

    private static String sessaoOpcional(Corpo b) {
        String s = b.textoAparado("session");
        if (s == null || s.isEmpty()) return null;
        if (!s.matches(SESSAO)) throw ErroHttp.invalido("Número inválido.");
        return s;
    }

    @GetMapping("/api/whatsapp/groups/copy")
    public Map<String, Object> importacoes(HttpServletRequest req) { Usuario.de(req).exigeAdmin(); return importacao.quadro(); }

    @PostMapping("/api/whatsapp/groups/copy/stop")
    public Map<String, Object> paraImportacao(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        return exige(() -> { importacao.para(new Corpo(corpo).texto("to")); return importacao.quadro(); });
    }

    @PostMapping("/api/whatsapp/groups/copy/settings")
    public Map<String, Object> ajustaImportacao(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        Integer batch = b.inteiro("batch"), pause = b.inteiro("pauseSec");
        int limite = faixa(b.inteiro("dailyLimit"), 1, 1000, -1, "O limite por dia");
        if (limite < 0) throw ErroHttp.invalido("Informe o limite por dia.");
        return exige(() -> { importacao.ajusta(b.texto("to"), batch == null ? null : faixa(batch, 1, 20, 5, "O lote"), pause == null ? null : faixa(pause, 10, 3600, 30, "A pausa"), limite); return importacao.quadro(); });
    }

    @PostMapping("/api/whatsapp/groups/copy/resume")
    public ResponseEntity<Map<String, Object>> continuaImportacao(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        Integer batch = b.inteiro("batch"), pause = b.inteiro("pauseSec");
        int limite = faixa(b.inteiro("dailyLimit"), 1, 1000, -1, "O limite por dia");
        if (limite < 0) throw ErroHttp.invalido("Informe o limite por dia.");
        String s = sessaoOpcional(b);
        return ResponseEntity.status(202).body(exige(() -> { importacao.continua(b.texto("to"), batch == null ? null : faixa(batch, 1, 20, 5, "O lote"), pause == null ? null : faixa(pause, 10, 3600, 30, "A pausa"), limite, s); return importacao.quadro(); }));
    }

    @DeleteMapping("/api/whatsapp/groups/copy/{to}")
    public Map<String, Object> tiraImportacao(@PathVariable String to, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        return exige(() -> { importacao.tira(to); return importacao.quadro(); });
    }

    @PostMapping("/api/whatsapp/groups/copy")
    public ResponseEntity<Map<String, Object>> importa(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        String from = b.textoAparado("from"), to = b.textoAparado("to");
        if (from != null && from.isEmpty()) from = null;
        if (from != null && !from.endsWith("@g.us")) throw ErroHttp.invalido("Grupo de origem inválido.");
        if (to == null || !to.endsWith("@g.us")) throw ErroHttp.invalido("Escolha o grupo de destino.");
        List<String> phones = b.tem("phones") ? b.listaTexto("phones") : null;
        if (phones != null) {
            if (phones.isEmpty() || phones.size() > 5000) throw ErroHttp.invalido("A lista deve ter de 1 a 5000 telefones.");
            for (String p : phones) if (!p.matches("\\d{10,15}")) throw ErroHttp.invalido("Telefone inválido na lista: " + p);
        }
        if (from == null && phones == null) throw ErroHttp.invalido("Escolha o grupo de origem ou um arquivo com os telefones.");
        if (to.equals(from)) throw ErroHttp.invalido("Escolha grupos diferentes.");
        String invite = b.textoAparado("inviteText");
        if (invite != null && invite.isEmpty()) invite = null;
        if (invite != null && (invite.length() > 1000 || !invite.contains("{link}"))) throw ErroHttp.invalido("A mensagem do convite precisa ter {link} no lugar do link do grupo.");
        int batch = faixa(b.inteiro("batch"), 1, 20, 5, "O lote"), pause = faixa(b.inteiro("pauseSec"), 10, 3600, 30, "A pausa"), limite = faixa(b.inteiro("dailyLimit"), 1, 1000, 50, "O limite por dia");
        String s = sessaoOpcional(b), fFrom = from, fInvite = invite;
        try { importacao.comeca(fFrom, phones, b.textoAparado("fileName"), to, batch, pause, limite, fInvite, s); }
        catch (IllegalStateException e) { throw new ErroHttp(409, e.getMessage()); }
        catch (Exception e) { throw conflito(e); }
        return ResponseEntity.status(202).body(importacao.quadro());
    }

    @PostMapping("/api/whatsapp/groups/copy/invite")
    public ResponseEntity<Map<String, Object>> convida(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        Corpo b = new Corpo(corpo);
        String texto = b.textoAparado("text");
        if (texto == null || texto.isEmpty() || texto.length() > 1000 || !texto.contains("{link}")) throw ErroHttp.invalido("A mensagem precisa ter {link} no lugar do link do grupo.");
        return ResponseEntity.status(202).body(exige(() -> { importacao.mandaConvites(b.texto("to"), texto); return importacao.quadro(); }));
    }
}
