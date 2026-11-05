package br.ofertasdahora.telegram;

import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/**
 * Contatos do Telegram → grupo de ofertas: o bot não coloca ninguém num grupo e só fala com quem tocou em "Iniciar".
 * Quem toca em Iniciar vira contato e recebe o convite do grupo escolhido (sozinho e em lote). Nunca oferta no privado.
 * Cada contato recebe o convite de um grupo uma vez só. Estado nos mesmos arquivos do sistema antigo (apps\api\.cache).
 */
@Service
public class ContatosTelegram {
    private static final Logger log = LoggerFactory.getLogger(ContatosTelegram.class);
    private static final long FOLGA_MS = 1200;
    private final Db db;
    private final TelegramBot bot;
    private final Path cache = DotEnv.raiz().resolve("../apps/api/.cache").normalize();
    private final Path arqConfig = cache.resolve("telegram-contacts.json"), arqConvites = cache.resolve("telegram-invites.json");
    private final Map<String, Object> progresso = new LinkedHashMap<>();
    private volatile boolean lendo = false;

    public ContatosTelegram(Db db, TelegramBot bot) {
        this.db = db;
        this.bot = bot;
        progresso.put("running", false); progresso.put("groupName", ""); progresso.put("total", 0); progresso.put("sent", 0); progresso.put("failed", 0);
        progresso.put("startedAt", null); progresso.put("finishedAt", null); progresso.put("errors", new ArrayList<String>());
    }

    private synchronized Map<String, Object> le(Path p) {
        try { if (Files.isRegularFile(p)) return new LinkedHashMap<>(Texto.mapa(Http.JSON.readValue(Files.readString(p), Object.class))); } catch (Exception ignorado) { }
        return new LinkedHashMap<>();
    }

    private synchronized void grava(Path p, Object v) {
        try { Files.createDirectories(p.getParent()); Path t = p.resolveSibling(p.getFileName() + ".tmp"); Files.writeString(t, Http.JSON.writeValueAsString(v)); Files.move(t, p, StandardCopyOption.REPLACE_EXISTING); }
        catch (Exception e) { log.warn("[telegram] não salvou {}: {}", p.getFileName(), e.getMessage()); }
    }

    public Map<String, Object> config() {
        Map<String, Object> j = le(arqConfig);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("autoInvite", j.get("autoInvite") == null || Boolean.TRUE.equals(j.get("autoInvite")));
        c.put("inviteGroupId", Texto.vazio(Texto.str(j.get("inviteGroupId"))) ? null : j.get("inviteGroupId"));
        return c;
    }

    public Map<String, Object> salvaConfig(Map<String, Object> patch) {
        Map<String, Object> c = config();
        c.putAll(patch);
        grava(arqConfig, c);
        return c;
    }

    private Map<String, Object> convitesDe(String groupId) { return Texto.mapa(le(arqConvites).get(groupId)); }

    private void marcaConvidado(String groupId, String id) {
        Map<String, Object> all = le(arqConvites);
        Map<String, Object> g = new LinkedHashMap<>(Texto.mapa(all.get(groupId)));
        g.put(id, Instant.now().toString());
        all.put(groupId, g);
        grava(arqConvites, all);
    }

    private static String primeiroNome(String n) { String s = n == null ? "" : n.trim(); return s.isEmpty() ? "tudo bem" : s.split(" ")[0]; }

    private static String textoConvite(String nome, String grupo, String link) {
        return "Oi, " + primeiroNome(nome) + "! 👋 Que bom ter você por aqui.\nEntre no nosso grupo *" + grupo + "* no Telegram: lá saem as *melhores ofertas do dia*, com foto, preço e link. É só tocar aqui:\n" + link + "\n\nTe espero lá! 🛍️";
    }

    /** Grupo de ofertas escolhido (um canal TELEGRAM que não seja contato). */
    private Map<String, Object> grupo(String userId, String groupId) {
        Map<String, Object> g = (userId == null
                ? db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND type = 'TELEGRAM'", groupId)
                : db.um("SELECT * FROM \"Channel\" WHERE id = :p0 AND \"userId\" = :p1 AND type = 'TELEGRAM'", groupId, userId))
                .orElseThrow(() -> new IllegalStateException("Grupo de ofertas não encontrado. Escolha um grupo do Telegram cadastrado."));
        if ("private".equals(Texto.mapa(g.get("configJson")).get("chatType"))) throw new IllegalStateException("Esse destino é um contato, não um grupo. Escolha um grupo ou canal.");
        return g;
    }

    /** Link de convite do grupo, criado uma vez e guardado no canal. */
    private String linkDoGrupo(Map<String, Object> g) {
        Map<String, Object> cfg = new LinkedHashMap<>(Texto.mapa(g.get("configJson")));
        if (!Texto.vazio(Texto.str(cfg.get("inviteLink")))) return String.valueOf(cfg.get("inviteLink"));
        String dest = String.valueOf(g.get("destination"));
        String link = bot.linkConvite(dest, cfg.get("username") != null ? String.valueOf(cfg.get("username")) : dest.startsWith("@") ? dest : null);
        cfg.put("inviteLink", link);
        db.atualiza("Channel", (String) g.get("id"), Map.of("configJson", cfg));
        return link;
    }

    /** Contatos que o bot conhece (tocaram em Iniciar e não bloquearam), com a data do convite do grupo escolhido. */
    public List<Map<String, Object>> contatos(String groupId) {
        Map<String, Object> feitos = groupId == null ? Map.of() : convitesDe(groupId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : bot.conhecidos()) {
            if (!"private".equals(c.get("type"))) continue;
            Map<String, Object> m = new LinkedHashMap<>(c);
            m.put("invitedAt", feitos.get(String.valueOf(((Number) c.get("id")).longValue())));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> progresso() { return progresso; }

    private void convida(Map<String, Object> c, String groupId, String nomeGrupo, String link) throws Exception {
        String id = String.valueOf(((Number) c.get("id")).longValue());
        try { bot.enviaOferta(id, textoConvite(String.valueOf(c.get("title")), nomeGrupo, link), null); }
        catch (IllegalStateException e) {
            if (!String.valueOf(e.getMessage()).contains("esperar um pouco")) throw e;
            Thread.sleep(4000);
            bot.enviaOferta(id, textoConvite(String.valueOf(c.get("title")), nomeGrupo, link), null);
        }
        marcaConvidado(groupId, id);
    }

    /** Em lote: convite do grupo para todos os contatos que ainda não receberam (ou só os ids), em segundo plano. */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> convidaEmLote(String userId, String groupId, List<String> ids, boolean deNovo) {
        if (Boolean.TRUE.equals(progresso.get("running"))) throw new IllegalStateException("Já tem um lote de convites em andamento. Aguarde terminar.");
        Map<String, Object> g = grupo(userId, groupId);
        String link = linkDoGrupo(g);
        try { bot.leAtualizacoes(); } catch (RuntimeException ignorado) { /* usa o que já conhecemos */ }
        List<Map<String, Object>> pessoas = contatos((String) g.get("id"));
        if (ids != null && !ids.isEmpty()) { Set<String> set = new HashSet<>(ids); pessoas = pessoas.stream().filter(p -> set.contains(String.valueOf(((Number) p.get("id")).longValue()))).toList(); }
        List<Map<String, Object>> todo = deNovo ? pessoas : pessoas.stream().filter(p -> p.get("invitedAt") == null).toList();
        String nome = String.valueOf(g.get("name"));
        progresso.put("running", !todo.isEmpty()); progresso.put("groupName", nome); progresso.put("total", todo.size()); progresso.put("sent", 0); progresso.put("failed", 0);
        progresso.put("startedAt", Instant.now().toString()); progresso.put("finishedAt", todo.isEmpty() ? Instant.now().toString() : null); progresso.put("errors", new ArrayList<String>());
        if (!todo.isEmpty()) {
            Thread.startVirtualThread(() -> {
                for (int i = 0; i < todo.size(); i++) {
                    Map<String, Object> c = todo.get(i);
                    try { if (i > 0) Thread.sleep(FOLGA_MS); convida(c, (String) g.get("id"), nome, link); progresso.put("sent", (Integer) progresso.get("sent") + 1); }
                    catch (Exception e) {
                        progresso.put("failed", (Integer) progresso.get("failed") + 1);
                        List<String> errs = (List<String>) progresso.get("errors");
                        if (errs.size() < 20) errs.add(c.get("title") + ": " + e.getMessage());
                    }
                }
                progresso.put("running", false); progresso.put("finishedAt", Instant.now().toString());
                log.info("[telegram] lote de convites para \"{}\": {} enviado(s), {} falha(s).", nome, progresso.get("sent"), progresso.get("failed"));
            });
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("queued", todo.size()); r.put("alreadyInvited", pessoas.size() - todo.size()); r.put("total", pessoas.size()); r.put("link", link); r.put("groupName", nome);
        return r;
    }

    /** A cada minuto: lê o bot; quem acabou de tocar em Iniciar recebe o convite do grupo, se o automático estiver ligado. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 15_000)
    public void verifica() {
        if (lendo || !bot.configurado()) return;
        lendo = true;
        try {
            List<Map<String, Object>> novos = bot.leAtualizacoes().stream().filter(c -> "private".equals(c.get("type"))).toList();
            Map<String, Object> cfg = config();
            if (novos.isEmpty() || !Boolean.TRUE.equals(cfg.get("autoInvite")) || cfg.get("inviteGroupId") == null || Boolean.TRUE.equals(progresso.get("running"))) return;
            Map<String, Object> g = grupo(null, String.valueOf(cfg.get("inviteGroupId")));
            String link = linkDoGrupo(g);
            Map<String, Object> feitos = convitesDe((String) g.get("id"));
            int i = 0;
            for (Map<String, Object> c : novos) {
                if (feitos.containsKey(String.valueOf(((Number) c.get("id")).longValue()))) continue;
                try { if (i++ > 0) Thread.sleep(FOLGA_MS); convida(c, (String) g.get("id"), String.valueOf(g.get("name")), link); log.info("[telegram] convite do grupo \"{}\" enviado sozinho para {}.", g.get("name"), c.get("title")); }
                catch (Exception e) { log.warn("[telegram] convite para {} falhou: {}", c.get("title"), e.getMessage()); }
            }
        } catch (RuntimeException e) {
            if (!String.valueOf(e.getMessage()).contains("não configurado")) log.warn("[telegram] leitura automática do bot falhou: {}", e.getMessage());
        } finally { lendo = false; }
    }
}
