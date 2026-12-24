package br.ofertasdahora.whatsapp;

import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import com.github.auties00.cobalt.client.linked.LinkedWhatsAppClient;
import com.github.auties00.cobalt.wire.core.jid.Jid;
import com.github.auties00.cobalt.wire.core.message.MessageInfo;
import com.github.auties00.cobalt.wire.linked.chat.ChatMessageInfo;
import com.github.auties00.cobalt.wire.linked.chat.group.*;
import com.github.auties00.cobalt.wire.linked.contact.ContactEditBuilder;
import com.github.auties00.cobalt.wire.linked.message.LinkedMessageContainer;
import com.github.auties00.cobalt.wire.linked.message.media.ImageMessage;
import com.github.auties00.cobalt.wire.linked.message.media.ImageMessageBuilder;
import com.github.auties00.cobalt.wire.linked.message.text.ExtendedTextMessage;
import com.github.auties00.cobalt.wire.linked.message.text.ExtendedTextMessageBuilder;
import com.github.auties00.cobalt.wire.linked.newsletter.Newsletter;
import com.github.auties00.cobalt.wire.linked.newsletter.NewsletterViewerRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Os números de WhatsApp do robô (principal, n2..n4 e o descartável) e tudo que se faz com eles:
 * grupos, envio de ofertas, canais do WhatsApp, membros, convites.
 * Grupo sai pelo número que está nele; privado responde pelo número que recebeu. O descartável só adiciona contatos.
 */
@Service
public class WhatsApp {
    private static final Logger log = LoggerFactory.getLogger("whatsapp");
    public static final String PRINCIPAL = "principal";
    public static final String DESCARTAVEL = "descartavel";
    public static final String NAO_CONECTADO = "WhatsApp não conectado. Escaneie o QR code em Canais.";
    public static final int MAX_NUMEROS = 4;

    private final Db db;
    private final Path base = DotEnv.raiz().resolve("dados/whatsapp-v2").normalize();
    private final Path arquivoContatos = base.resolve("contatos.json");
    private final ScheduledExecutorService agenda = Executors.newScheduledThreadPool(2, r -> { Thread t = new Thread(r, "whatsapp"); t.setDaemon(true); return t; });
    private final Map<String, WaSessao> sessoes = new ConcurrentHashMap<>();
    /** Por qual número cada contato falou por último (a resposta sai pelo mesmo). */
    private final Map<String, String> ultimaSessao = new ConcurrentHashMap<>();
    private final Map<String, String> nomesGrupos = new ConcurrentHashMap<>();
    private final List<Consumer<Recebida>> ouvintesMensagem = new CopyOnWriteArrayList<>();
    private final List<Consumer<Movimento>> ouvintesGrupo = new CopyOnWriteArrayList<>();
    private volatile ScheduledFuture<?> gravaContatos;

    public WhatsApp(Db db) {
        this.db = db;
        sessao(PRINCIPAL);
        sessao(DESCARTAVEL);
        try (Stream<Path> s = Files.isDirectory(base) ? Files.list(base) : Stream.empty()) {
            for (Path p : s.toList()) { String n = p.getFileName().toString(); if (n.matches("n\\d+")) sessao(n); }
        } catch (Exception ignorado) { }
        try {
            if (Files.isRegularFile(arquivoContatos)) Texto.mapa(Http.JSON.readValue(Files.readString(arquivoContatos), Object.class)).forEach((k, v) -> ultimaSessao.put(k, String.valueOf(v)));
        } catch (Exception ignorado) { }
        // A pasta da biblioteca antiga (0.0.10) não serve na nova: as sessões de lá não abrem mais.
        WaSessao.apaga(DotEnv.raiz().resolve("dados/whatsapp").normalize());
    }

    /** Mensagem enviada sem confirmação do WhatsApp dentro do prazo: pode ter saído (não reenviar). */
    public static class SemConfirmacao extends Exception {
        public SemConfirmacao(String m) { super(m); }
    }

    /** Envio com prazo: tempo esgotado vira SemConfirmacao (a mensagem pode ter saído). */
    private static void enviaComPrazo(Callable<?> f, int seg) throws Exception {
        try { comPrazo(f, seg); }
        catch (IllegalStateException e) {
            if (String.valueOf(e.getMessage()).contains("não respondeu a tempo")) throw new SemConfirmacao(e.getMessage());
            throw e;
        }
    }

    /** As chamadas da biblioteca esperam a resposta do WhatsApp: aqui com prazo, para nada ficar travado. */
    static <T> T comPrazo(Callable<T> f, int seg) throws Exception {
        CompletableFuture<T> cf = new CompletableFuture<>();
        Thread t = Thread.startVirtualThread(() -> { try { cf.complete(f.call()); } catch (Throwable e) { cf.completeExceptionally(e); } });
        try { return cf.get(seg, TimeUnit.SECONDS); }
        catch (ExecutionException e) { throw e.getCause() instanceof Exception x ? x : new IllegalStateException(e.getCause()); }
        catch (TimeoutException e) { t.interrupt(); throw new IllegalStateException("O WhatsApp não respondeu a tempo."); }
    }

    private WaSessao sessao(String id) { return sessoes.computeIfAbsent(id, k -> new WaSessao(k, base, this, agenda)); }

    private static int ordem(String id) { return PRINCIPAL.equals(id) ? -1 : DESCARTAVEL.equals(id) ? Integer.MAX_VALUE : Integer.parseInt(id.substring(1)); }

    private List<WaSessao> ordenadas() { return sessoes.values().stream().sorted(Comparator.comparingInt(s -> ordem(s.id))).toList(); }

    /** Os que mandam ofertas e atendem clientes (o descartável fica de fora). */
    private List<WaSessao> servico() { return ordenadas().stream().filter(s -> !s.descartavel()).toList(); }

    private List<WaSessao> conectadas() { return ordenadas().stream().filter(s -> "connected".equals(s.status)).toList(); }

    /**
     * Pausa de segurança: com o arquivo dados\whatsapp-v2\PAUSADO, o sistema não reconecta o WhatsApp sozinho
     * (a parte nativa da biblioteca derrubou o Java inteiro em 2026-11-05; assim o painel continua no ar).
     */
    public boolean pausado() { return Files.exists(base.resolve("PAUSADO")); }

    /** Ao ligar o sistema: reconecta os números que já estavam pareados. */
    @EventListener(ApplicationReadyEvent.class)
    public void reconectaSalvas() {
        if (pausado()) { log.warn("[whatsapp] em pausa (arquivo dados\\whatsapp-v2\\PAUSADO): não reconecto sozinho."); return; }
        for (WaSessao s : ordenadas()) if (s.temSessao()) s.conecta();
    }

    /** Vigia: desconectado com sessão salva, ou conexão que morreu sem aviso, reconecta (ver WaSessao.confere). */
    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void vigia() {
        if (pausado()) return;
        for (WaSessao s : sessoes.values()) {
            try { s.confere(); } catch (RuntimeException e) { s.log("Vigia falhou: " + e.getMessage()); }
        }
    }

    // ---------- estado e números ----------

    public List<Map<String, Object>> estados() { return ordenadas().stream().map(WaSessao::estado).toList(); }

    public Map<String, Object> estado(String id) {
        WaSessao s = sessoes.get(id);
        return s != null ? s.estado() : new WaSessao(id, base, this, agenda).estado();
    }

    public boolean existe(String id) { return sessoes.containsKey(id); }

    public boolean algumConectado() { return servico().stream().anyMatch(s -> "connected".equals(s.status)); }

    public void conecta(String id) {
        if (pausado()) {
            sessao(id).lastError = "O WhatsApp está em pausa para manutenção (o robô está sendo ajustado). Volta em breve.";
            return;
        }
        sessao(id).conecta();
    }

    /** Mais um número: reaproveita um extra sem pareamento ou cria n2, n3... e já começa a gerar o QR. */
    public String novoNumero() {
        Optional<WaSessao> livre = servico().stream().filter(s -> !s.principal() && "disconnected".equals(s.status) && !s.temSessao()).findFirst();
        if (servico().size() >= MAX_NUMEROS && livre.isEmpty()) throw new IllegalStateException("Já são " + MAX_NUMEROS + " números, o máximo. Desconecte algum antes de adicionar outro.");
        String id = livre.map(s -> s.id).orElse(null);
        if (id == null) { int n = 2; while (sessoes.containsKey("n" + n)) n++; id = "n" + n; }
        conecta(id);
        return id;
    }

    public void defineNome(String id, String nome) throws Exception { sessao(id).defineNome(nome); }

    /** Desconecta. Principal e descartável continuam na lista; um extra some. */
    public void sai(String id) {
        WaSessao s = sessoes.get(id);
        if (s == null) return;
        s.sai(true);
        if (!PRINCIPAL.equals(id) && !DESCARTAVEL.equals(id)) sessoes.remove(id);
    }

    WaSessao outraComONumero(WaSessao eu) {
        return sessoes.values().stream().filter(o -> o != eu && o.meId != null && o.meId.equals(eu.meId) && "connected".equals(o.status)).findFirst().orElse(null);
    }

    /** Números conectados que estão no grupo. */
    public List<String> sessoesDoGrupo(String groupId) { return conectadas().stream().filter(s -> s.grupos.contains(groupId)).map(s -> s.id).toList(); }

    // ---------- roteamento ----------

    /**
     * Por qual número falar: grupo → um conectado que está nele; contato → o número pelo qual falou por último.
     * Se o número certo estiver fora do ar, devolve ele mesmo (o envio espera ele voltar). O descartável nunca é escolhido aqui.
     */
    public WaSessao paraJid(String jid) {
        List<WaSessao> all = servico();
        List<WaSessao> on = all.stream().filter(s -> "connected".equals(s.status)).toList();
        if (jid.endsWith("@g.us")) {
            WaSessao hit = on.stream().filter(s -> s.grupos.contains(jid)).findFirst().orElse(null);
            if (hit == null && !on.isEmpty()) {
                for (WaSessao s : on) if (System.currentTimeMillis() - s.gruposEm > 60_000) { try { atualizaGrupos(s); } catch (RuntimeException ignorado) { } }
                hit = on.stream().filter(s -> s.grupos.contains(jid)).findFirst().orElse(null);
            }
            if (hit == null) hit = all.stream().filter(s -> s.grupos.contains(jid)).findFirst().orElse(null);
            if (hit != null) return hit;
        } else {
            String last = ultimaSessao.get(jid);
            if (last != null && sessoes.containsKey(last)) return sessoes.get(last);
        }
        WaSessao p = sessoes.get(PRINCIPAL);
        return "connected".equals(p.status) || on.isEmpty() ? p : on.get(0);
    }

    private WaSessao via(String jid, String via) {
        if (via == null) return paraJid(jid);
        WaSessao s = sessoes.get(via);
        if (s == null) throw new IllegalStateException("Esse número não está mais na lista. Escolha outro em Canais.");
        return s;
    }

    void lembra(String jid, String sessao) {
        if (sessao.equals(ultimaSessao.put(jid, sessao))) return;
        if (gravaContatos == null || gravaContatos.isDone()) gravaContatos = agenda.schedule(() -> {
            try { Files.createDirectories(base); Path tmp = arquivoContatos.resolveSibling("contatos.json.tmp"); Files.writeString(tmp, Http.JSON.writeValueAsString(ultimaSessao)); Files.move(tmp, arquivoContatos, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            catch (Exception ignorado) { }
        }, 5, TimeUnit.SECONDS);
    }

    // ---------- grupos ----------

    public record Grupo(String id, String name, int participants, String session, List<String> sessions, List<String> admins) {}

    private final Map<String, Object[]> metaCache = new ConcurrentHashMap<>(); // "grupo|sessão" → {GroupMetadata, instante}

    private GroupMetadata meta(WaSessao s, String groupId, boolean fresco) throws Exception {
        String k = groupId + "|" + s.id;
        Object[] c = metaCache.get(k);
        if (!fresco && c != null && System.currentTimeMillis() - (Long) c[1] < 10 * 60_000) return (GroupMetadata) c[0];
        LinkedWhatsAppClient api = s.api();
        GroupMetadata m = comPrazo(() -> api.queryGroupInfo(Jid.of(groupId)), 30).orElseThrow(() -> new IllegalStateException("O WhatsApp não devolveu os dados do grupo."));
        guarda(s, m);
        return m;
    }

    private void guarda(WaSessao s, GroupMetadata m) {
        metaCache.put(m.jid().toString() + "|" + s.id, new Object[]{m, System.currentTimeMillis()});
    }

    private static boolean ehAdmin(GroupParticipant p) {
        return p.rank().map(r -> r == GroupPartipantRole.ADMIN || r == GroupPartipantRole.FOUNDER).orElse(false);
    }

    private boolean admin(WaSessao s, GroupMetadata m) {
        for (GroupParticipant p : m.participants()) if (ehAdmin(p) && s.ehMeu(p.userJid())) return true;
        return false;
    }

    /** Algum número nosso é administrador do grupo? Pelos últimos dados lidos, sem consultar o WhatsApp. */
    public boolean somosAdmin(String groupId) {
        for (WaSessao s : sessoes.values()) {
            Object[] c = metaCache.get(groupId + "|" + s.id);
            if (c != null && admin(s, (GroupMetadata) c[0])) return true;
        }
        return false;
    }

    /** Grupos de um número (uma consulta só ao WhatsApp), com nome, membros e se ele é administrador. */
    List<Grupo> atualizaGrupos(WaSessao s) {
        LinkedWhatsAppClient api;
        try { api = s.api(); } catch (WaSessao.NaoConectado e) { throw new IllegalStateException(e.getMessage()); }
        List<GroupMetadata> lista;
        try { lista = comPrazo(() -> api.queryParticipatingGroups(true, true), 60); }
        catch (Exception e) { throw new IllegalStateException("Não consegui ler os grupos: " + e.getMessage()); }
        List<Grupo> out = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (GroupMetadata m : lista) {
            String gid = m.jid().toString();
            if (!gid.endsWith("@g.us")) continue;
            ids.add(gid);
            guarda(s, m);
            String nome = m.subject() == null || m.subject().isBlank() ? gid : m.subject();
            nomesGrupos.put(gid, nome);
            boolean adm = admin(s, m);
            int n = m.participants().isEmpty() ? m.size().orElse(0) : m.participants().size();
            out.add(new Grupo(gid, nome, n, s.id, new ArrayList<>(List.of(s.id)), adm ? new ArrayList<>(List.of(s.id)) : new ArrayList<>()));
        }
        s.grupos.clear(); s.grupos.addAll(ids);
        s.gruposEm = System.currentTimeMillis();
        s.salvaGrupos();
        return out;
    }

    /** Grupos de todos os números conectados; grupo em que dois números estão aparece uma vez, com a lista deles. */
    public List<Grupo> grupos() {
        List<WaSessao> on = conectadas();
        if (on.isEmpty()) throw new IllegalStateException(NAO_CONECTADO);
        Map<String, Grupo> byId = new LinkedHashMap<>();
        RuntimeException ultimo = null;
        for (WaSessao s : on) {
            List<Grupo> l;
            try { l = atualizaGrupos(s); } catch (RuntimeException e) { ultimo = e; continue; }
            for (Grupo g : l) {
                Grupo have = byId.get(g.id());
                if (have == null) byId.put(g.id(), g);
                else { have.sessions().addAll(g.sessions()); have.admins().addAll(g.admins()); }
            }
        }
        if (byId.isEmpty() && ultimo != null) throw ultimo;
        List<Grupo> out = new ArrayList<>(byId.values());
        out.sort(Comparator.comparing(g -> Texto.fold(g.name())));
        return out;
    }

    public String nomeGrupo(String id) { return nomesGrupos.get(id); }

    private volatile long gruposAvisoLidosEm = 0;

    /**
     * Grupo dos avisos do monitor (2026-12-24, escolha do usuário): os avisos no privado chegavam como "Aguardando
     * mensagem" no celular, e os grupos funcionam. O robô usa o grupo em que está com "aviso" no nome (ex.: "Avisos do
     * Robô"); sem ele, null (o aviso vai no privado, como antes). Grupo novo aparece em até 5 min (relê a lista).
     */
    public String grupoDeAvisos() {
        String id = achaGrupoDeAvisos();
        long agora = System.currentTimeMillis();
        if (id == null && agora - gruposAvisoLidosEm > 5 * 60_000L) {
            gruposAvisoLidosEm = agora;
            try { grupos(); } catch (RuntimeException ignorado) { }
            id = achaGrupoDeAvisos();
        }
        return id;
    }

    private String achaGrupoDeAvisos() {
        Set<String> meus = new HashSet<>();
        for (WaSessao s : conectadas()) meus.addAll(s.grupos);
        return nomesGrupos.entrySet().stream()
                .filter(e -> meus.contains(e.getKey()) && Texto.fold(e.getValue()).contains("aviso"))
                .map(Map.Entry::getKey).sorted().findFirst().orElse(null);
    }

    public record Membro(String jid, String phone, boolean admin) {}

    /** Telefone do membro: direto do endereço ou, se vier como @lid, pela tabela de equivalência da conta. */
    private static String telefone(LinkedWhatsAppClient api, Jid j) {
        if (j.hasUserServer() || j.server().address().equals("c.us")) return j.user();
        if (j.hasLidServer()) {
            try { return api.store().contactStore().findPhoneByLid(j.withoutData()).map(Jid::user).orElse(null); } catch (RuntimeException e) { return null; }
        }
        return null;
    }

    /** Membros de um grupo (o próprio número fica de fora). */
    public Map<String, Object> membros(String groupId, String via) throws Exception {
        WaSessao s = via(groupId, via);
        GroupMetadata m = meta(s, groupId, true);
        LinkedWhatsAppClient api = s.api();
        List<Membro> list = new ArrayList<>();
        for (GroupParticipant p : m.participants()) {
            if (s.ehMeu(p.userJid())) continue;
            String phone = telefone(api, p.userJid());
            list.add(new Membro(phone != null ? phone + "@s.whatsapp.net" : p.userJid().withoutData().toString(), phone, ehAdmin(p)));
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("name", m.subject() == null || m.subject().isBlank() ? groupId : m.subject());
        r.put("members", list);
        return r;
    }

    public String linkConvite(String groupId, String via) throws Exception {
        LinkedWhatsAppClient api = via(groupId, via).api();
        String code = comPrazo(() -> api.queryGroupInviteCode(Jid.of(groupId)), 30).orElse(null);
        if (code == null || code.isBlank()) throw new IllegalStateException("O WhatsApp não devolveu o link de convite deste grupo.");
        return "https://chat.whatsapp.com/" + code;
    }

    public record InfoGrupo(String desc, long ephemeral) {}

    /** Descrição atual e prazo das mensagens temporárias (segundos; 0 = desligado). */
    public InfoGrupo infoGrupo(String groupId, String via) throws Exception {
        GroupMetadata m = meta(via(groupId, via), groupId, true);
        Integer eph = m.ephemeralExpiration().map(t -> t.periodSeconds()).orElse(0);
        return new InfoGrupo(m.description().orElse(""), eph == null ? 0 : eph);
    }

    public void mudaDescricao(String groupId, String texto, String via) throws Exception {
        LinkedWhatsAppClient api = via(groupId, via).api();
        comPrazo(() -> api.editGroupMetadata(new GroupMetadataEditBuilder().group(Jid.of(groupId)).description(GroupDescription.of(texto)).build()), 30);
        metaCache.keySet().removeIf(k -> k.startsWith(groupId + "|"));
    }

    // ---------- membros: conferir, adicionar, remover ----------

    private static String nu(String j) { return j == null ? "" : j.split("@")[0].split(":")[0]; }

    /** Este telefone (ou id @lid) é de um dos nossos números? */
    public boolean ehNosso(String member) {
        String k = nu(member);
        return !k.isEmpty() && sessoes.values().stream().anyMatch(s -> k.equals(s.meId) || k.equals(s.meLid));
    }

    /** Um membro do grupo: id com que o grupo o chama, telefone (se souber), se é admin e se é número nosso. */
    public record InfoMembro(String id, String phone, String name, boolean admin, boolean mine) {}

    public record MembrosGrupo(String name, boolean admin, String session, List<InfoMembro> members) {}

    /** Membros lidos por um número nosso que está no grupo, de preferência administrador (só admin remove alguém). */
    public MembrosGrupo membrosParaProtecao(String groupId) throws Exception {
        List<WaSessao> on = conectadas();
        if (on.isEmpty()) throw new IllegalStateException(NAO_CONECTADO);
        List<WaSessao> noGrupo = on.stream().filter(s -> s.grupos.contains(groupId)).toList();
        MembrosGrupo melhor = null;
        Exception erro = null;
        for (WaSessao s : noGrupo.isEmpty() ? on : noGrupo) {
            try {
                GroupMetadata m = meta(s, groupId, true);
                LinkedWhatsAppClient api = s.api();
                boolean adm = admin(s, m);
                List<InfoMembro> l = new ArrayList<>();
                for (GroupParticipant p : m.participants()) {
                    Jid j = p.userJid();
                    String nome = api.store().contactStore().findContactByJid(j).flatMap(c -> c.chosenName().or(c::fullName)).orElse(null);
                    String phone = telefone(api, j);
                    l.add(new InfoMembro(j.withoutData().toString(), phone, nome, ehAdmin(p), ehNosso(j.user()) || (phone != null && ehNosso(phone))));
                }
                melhor = new MembrosGrupo(m.subject() == null || m.subject().isBlank() ? nomesGrupos.getOrDefault(groupId, groupId) : m.subject(), adm, s.id, l);
                if (adm) break;
            } catch (Exception e) { erro = e; }
        }
        if (melhor == null) throw new IllegalStateException(erro != null ? "Não consegui ler os membros do grupo: " + erro.getMessage() : "Nenhum número nosso está neste grupo.");
        return melhor;
    }

    private static String motivoRemocao(GroupParticipantStatus st) {
        return switch (st) {
            case OK -> null;
            case NOT_AUTHORIZED, NOT_ALLOWED -> "o WhatsApp não deixou (o nosso número não é administrador, ou a pessoa é)";
            case NOT_ACCEPTABLE -> "a pessoa já não estava no grupo";
            default -> "o WhatsApp recusou (" + st.name() + ")";
        };
    }

    /** Remove membros (um número nosso precisa ser admin). Devolve, para cada pedido, null (saiu) ou o motivo. */
    public Map<String, String> remove(String groupId, List<String> membros) throws Exception {
        if (membros.isEmpty()) return Map.of();
        MembrosGrupo g = membrosParaProtecao(groupId);
        if (!g.admin()) throw new IllegalStateException("Nenhum número nosso é administrador deste grupo, então não dá para remover ninguém. Promova o número principal a administrador no WhatsApp.");
        LinkedWhatsAppClient api = sessoes.get(g.session()).api();
        Map<String, String> idPorPedido = new LinkedHashMap<>();
        for (String m : membros) {
            String k = nu(m);
            String id = g.members().stream().filter(x -> nu(x.id()).equals(k) || k.equals(x.phone())).map(InfoMembro::id).findFirst().orElse(m.contains("@") ? m : m + "@s.whatsapp.net");
            idPorPedido.put(m, id);
        }
        Map<Jid, GroupParticipantStatus> res;
        try { res = comPrazo(() -> api.removeGroupParticipants(Jid.of(groupId), idPorPedido.values().stream().map(Jid::of).toList()), 60); }
        finally { metaCache.keySet().removeIf(k -> k.startsWith(groupId + "|")); }
        Map<String, GroupParticipantStatus> porUser = new HashMap<>();
        res.forEach((j, st) -> porUser.put(j.user(), st));
        Map<String, String> out = new LinkedHashMap<>();
        idPorPedido.forEach((pedido, id) -> out.put(pedido, motivoRemocao(porUser.getOrDefault(nu(id), GroupParticipantStatus.UNKNOWN))));
        return out;
    }

    /**
     * Formato mais provável de um celular brasileiro no WhatsApp, para quando a conferência não responde: DDD 11 a 28
     * fica com o 9; DDD 31 para cima vai sem o 9 (contas antigas, a maioria). Caso real em 2026-12-09: (44) 99841-5604
     * com o 9 era recusado ("privacy tokens 400") e o próprio robô é 554491714202. Outros números ficam como vieram.
     */
    public static String formatoProvavelBr(String telefone) {
        String d = telefone.replaceAll("\\D", "");
        Matcher m = Pattern.compile("^55(\\d{2})9(\\d{8})$").matcher(d);
        if (m.find() && Integer.parseInt(m.group(1)) >= 31) return "55" + m.group(1) + m.group(2);
        return d;
    }

    /** Endereço real de um telefone no WhatsApp (tenta também sem o nono dígito, Brasil). null = sem WhatsApp. */
    public String resolveTelefone(String telefone, String via) throws Exception {
        String d = telefone.replaceAll("\\D", "");
        WaSessao s = via != null ? sessoes.get(via) : paraJid(d + "@s.whatsapp.net");
        if (s == null) throw new IllegalStateException("Esse número não está mais na lista.");
        LinkedWhatsAppClient api = s.api();
        List<String> tentativas = new ArrayList<>(List.of(d));
        Matcher br = Pattern.compile("^55(\\d{2})9(\\d{8})$").matcher(d);
        if (br.find()) tentativas.add("55" + br.group(1) + br.group(2));
        // Uma tentativa que não responde não impede a outra (2026-12-09: a consulta com o 9 estourou o prazo e o número
        // ficou salvo com o 9, que o WhatsApp recusa para quem é registrado sem ele). Só dá erro se nenhuma confirmou.
        Exception falha = null;
        for (String t : tentativas) {
            Jid j = Jid.of(t + "@s.whatsapp.net");
            try { if (Boolean.TRUE.equals(comPrazo(() -> api.hasWhatsapp(j), 20))) return j.toString(); }
            catch (WaSessao.NaoConectado e) { throw e; }
            catch (Exception e) { falha = e; }
        }
        if (falha != null) throw falha;
        return null;
    }

    public record ResultadoAdicao(String jid, String result, String reason) {}

    /**
     * Adiciona contatos ao grupo (é preciso ser administrador). Confere antes se o número tem WhatsApp (e acha o formato
     * certo, celular antigo sem o 9). Agenda temporária: salva cada número nos contatos antes e tira depois — quem tem a
     * privacidade "só meus contatos" aceita ser adicionado por quem o tem na agenda.
     */
    public List<ResultadoAdicao> adiciona(String groupId, List<String> jids, String via) throws Exception {
        WaSessao s = via(groupId, via);
        LinkedWhatsAppClient api = s.api();
        Map<String, ResultadoAdicao> out = new LinkedHashMap<>();
        Map<String, String> real = new LinkedHashMap<>(); // jid real → como veio
        int i = 0;
        for (String jid : jids) {
            if (i++ > 0) Thread.sleep(1000 + (long) (Math.random() * 2000));
            try {
                String r = resolveTelefone(nu(jid), s.id);
                if (r != null) real.put(r, jid); else out.put(jid, new ResultadoAdicao(jid, "failed", "número sem WhatsApp"));
            } catch (WaSessao.NaoConectado e) { throw e; }
            catch (Exception e) { real.put(jid, jid); }
        }
        if (!real.isEmpty()) {
            List<String> salvos = new ArrayList<>();
            for (String rj : real.keySet()) {
                String nome = "Oferta +" + nu(rj);
                try { comPrazo(() -> { api.editContact(new ContactEditBuilder().contact(Jid.of(rj)).fullName(nome).firstName(nome).syncToAddressbook(true).build()); return null; }, 20); salvos.add(rj); }
                catch (Exception e) { log.warn("[grupo] não salvou {} na agenda: {}", nu(rj), e.getMessage()); }
                Thread.sleep(400 + (long) (Math.random() * 500));
            }
            if (!salvos.isEmpty()) Thread.sleep(3000 + (long) (Math.random() * 2000));
            Map<Jid, GroupParticipantStatus> res;
            try { res = comPrazo(() -> api.addGroupParticipants(Jid.of(groupId), real.keySet().stream().map(Jid::of).toList()), 90); }
            finally {
                for (String rj : salvos) {
                    try { comPrazo(() -> { api.deleteContact(Jid.of(rj)); return null; }, 20); } catch (Exception e) { log.warn("[grupo] não tirou {} da agenda: {}", nu(rj), e.getMessage()); }
                    Thread.sleep(200 + (long) (Math.random() * 300));
                }
                metaCache.keySet().removeIf(k -> k.startsWith(groupId + "|"));
            }
            Map<String, GroupParticipantStatus> porUser = new HashMap<>();
            res.forEach((j, st) -> porUser.put(j.user(), st));
            real.forEach((rj, jid) -> {
                GroupParticipantStatus st = porUser.getOrDefault(nu(rj), GroupParticipantStatus.UNKNOWN);
                out.put(jid, switch (st) {
                    case OK -> new ResultadoAdicao(jid, "added", null);
                    case ALREADY_IN_GROUP -> new ResultadoAdicao(jid, "already", null);
                    case NOT_ALLOWED -> new ResultadoAdicao(jid, "privacy", null); // só entra por convite
                    case NOT_WHATSAPP_USER -> new ResultadoAdicao(jid, "failed", "número sem WhatsApp");
                    case NOT_AUTHORIZED -> new ResultadoAdicao(jid, "failed", "o contato bloqueou o seu número, ou o nosso número não é administrador");
                    case NOT_ACCEPTABLE -> new ResultadoAdicao(jid, "failed", "saiu do grupo há pouco (o WhatsApp não deixa adicionar de volta logo)");
                    case RATE_LIMITED -> new ResultadoAdicao(jid, "failed", "o WhatsApp limitou as adições por enquanto");
                    default -> new ResultadoAdicao(jid, "failed", "o WhatsApp não respondeu sobre este número");
                });
            });
        }
        List<ResultadoAdicao> lista = new ArrayList<>();
        for (String jid : jids) lista.add(out.get(jid));
        return lista;
    }

    // ---------- envio ----------

    private static Jid destino(String jid) {
        return Jid.of(jid.contains("@") ? jid : jid.replaceAll("\\D", "") + "@s.whatsapp.net");
    }

    /**
     * Destino de envio. Conversa privada vai pelo endereço @lid quando a conta conhece a equivalência (2026-12-24:
     * os avisos para o número de telefone chegavam como "Aguardando mensagem" no celular, que já usa @lid nas
     * conversas privadas). Se a conta não conhece, pergunta ao WhatsApp (consulta "lid" do usync) e guarda.
     * Grupo, canal e telefone sem @lid ficam como vieram.
     */
    private static Jid destino(LinkedWhatsAppClient api, String jid) {
        Jid to = destino(jid);
        if (!to.hasUserServer()) return to;
        Jid fone = to.withoutData();
        Jid guardado = lidPorTelefone.get(fone.user());
        if (guardado != null) return guardado;
        try {
            Optional<Jid> lid = api.store().contactStore().findLidByPhone(fone);
            if (lid.isPresent()) return lid.get().withoutData();
        } catch (RuntimeException ignorado) { }
        try {
            var consulta = com.github.auties00.cobalt.wire.stanza.usync.UsyncQuery.ofLid()
                    .withUser(com.github.auties00.cobalt.wire.stanza.usync.UsyncUser.byPhoneJid(fone));
            var res = comPrazo(() -> api.sendNode(consulta), 20);
            for (var u : res.users()) {
                Optional<Jid> lid = u.getProtocolResult(com.github.auties00.cobalt.wire.stanza.usync.protocol.UsyncLidProtocol.NAME)
                        .filter(r -> r instanceof com.github.auties00.cobalt.wire.stanza.usync.result.LidResult)
                        .flatMap(r -> ((com.github.auties00.cobalt.wire.stanza.usync.result.LidResult) r).lid());
                if (lid.isPresent() && lid.get().hasLidServer()) {
                    Jid l = lid.get().withoutData();
                    lidPorTelefone.put(fone.user(), l);
                    return l;
                }
            }
        } catch (Exception e) {
            log.warn("[whatsapp] não consegui descobrir o @lid de +{}: {}", fone.user(), e.getMessage());
        }
        return to;
    }

    /** @lid descoberto pela consulta ao WhatsApp, por telefone (a conta nem sempre guarda a equivalência). */
    private static final Map<String, Jid> lidPorTelefone = new ConcurrentHashMap<>();

    // NUNCA usar api.uploadMedia: a subida de foto passa pelo FFmpeg nativo da biblioteca e derrubou o Java
    // inteiro em 2026-11-05 (EXCEPTION_ACCESS_VIOLATION em cobalt-native.dll). Oferta com foto vai como cartão.

    /** Primeiro link do texto (para virar o cartão quando a oferta tem foto). */
    private static String primeiroLink(String texto) {
        Matcher m = Pattern.compile("https?://\\S+").matcher(texto == null ? "" : texto);
        return m.find() ? m.group() : null;
    }

    /**
     * Texto. Com foto, vai como cartão com a miniatura da foto (o link do texto abre ao tocar).
     * NÃO usa foto com legenda: a subida de foto da biblioteca passa pelo FFmpeg nativo, que derrubou o Java
     * inteiro em 2026-11-05 (EXCEPTION_ACCESS_VIOLATION em cobalt-native.dll, avformat_close_input).
     */
    public void enviaTexto(String jid, String texto, String imageUrl, String via) throws Exception {
        WaSessao s = via(jid, via);
        LinkedWhatsAppClient api = s.api();
        Jid to = destino(api, jid);
        if (destino(jid).hasUserServer()) s.log("Mensagem privada para +" + nu(jid) + (to.hasLidServer() ? " pelo endereço @lid." : " pelo telefone (a conta ainda não conhece o @lid desse número)."));
        String link = primeiroLink(texto);
        if (jid.endsWith("@newsletter") && imageUrl != null && imageUrl.matches("(?i)^https?://.*")) {
            if (enviaFotoCanal(s, api, jid, texto, imageUrl)) return;
            enviaComPrazo(() -> api.sendMessage(to, LinkedMessageContainer.of(texto)), 60);
            return;
        }
        if (jid.endsWith("@g.us") && imageUrl != null && imageUrl.matches("(?i)^https?://.*") && enviaFotoGrupo(s, api, jid, texto, imageUrl)) return;
        if (imageUrl != null && imageUrl.matches("(?i)^https?://.*") && link != null && !jid.endsWith("@newsletter")) {
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("url", link);
            card.put("title", texto.lines().filter(l -> l.matches(".*\\p{L}.*")).findFirst().orElse("Oferta").replaceAll("[*_~]", "").trim());
            card.put("description", "");
            card.put("imageUrl", imageUrl);
            enviaCartaoDireto(s, api, jid, texto, card);
            return;
        }
        enviaComPrazo(() -> api.sendMessage(to, LinkedMessageContainer.of(texto)), 60);
    }

    /** Cartão (texto com prévia montada por nós e miniatura embutida). Sem miniatura se a foto não baixar. */
    private void enviaCartaoDireto(WaSessao s, LinkedWhatsAppClient api, String jid, String texto, Map<String, Object> card) throws Exception {
        String url = Texto.str(card.get("url")), title = Texto.str(card.get("title")), desc = Texto.str(card.get("description")), img = Texto.str(card.get("imageUrl"));
        String body = url != null && !texto.contains(url) ? texto.stripTrailing() + "\n" + url : texto;
        // Canal do WhatsApp: a biblioteca recusa texto com prévia de link ("Invalid message type"); o listão de
        // cupons (cartão sem foto) falhava sempre no canal. Lá vai como texto simples, com o link no corpo.
        if (jid.endsWith("@newsletter")) {
            enviaComPrazo(() -> api.sendMessage(destino(jid), LinkedMessageContainer.of(body)), 60);
            return;
        }
        ExtendedTextMessageBuilder b = new ExtendedTextMessageBuilder().text(body).description(desc == null ? "" : desc);
        if (url != null) b.matchedText(url);
        if (title != null) b.title(title);
        if (img != null && img.matches("(?i)^https?://.*")) {
            try { b.jpegThumbnail(Midia.miniatura(Midia.baixa(img).bytes(), 300)); }
            catch (Exception e) { s.log("Cartão sem foto (não consegui preparar a imagem): " + e.getMessage()); }
        }
        ExtendedTextMessage msg = b.build();
        enviaComPrazo(() -> api.sendMessage(destino(api, jid), LinkedMessageContainer.of(msg)), 60);
    }

    /**
     * Texto + cartão de pré-visualização do link (miniatura embutida, aparece no grupo sem baixar).
     * No canal do WhatsApp a oferta vai como foto com legenda (o cartão lá só mostra miniatura pequena).
     * Falhou o cartão? Vai como foto com legenda.
     */
    public void enviaCartao(String jid, String texto, Map<String, Object> card, String via) throws Exception {
        WaSessao s = via(jid, via);
        LinkedWhatsAppClient api = s.api();
        // Sem "plano B" que reenvia em texto: se o envio do cartão falhar ou demorar, ele pode ter saído e o texto
        // duplicaria a oferta. Falha na miniatura já é tratada dentro (o cartão vai sem foto).
        String img = Texto.str(card.get("imageUrl"));
        if (jid.endsWith("@newsletter") && img != null && img.matches("(?i)^https?://.*")) {
            String url = Texto.str(card.get("url"));
            String corpo = url != null && !texto.contains(url) ? texto.stripTrailing() + "\n" + url : texto;
            if (enviaFotoCanal(s, api, jid, corpo, img)) return;
        }
        // Grupo: foto grande com legenda (pedido do usuário em 2026-12-08: no cartão a foto ficava pequena e o texto
        // chamava mais atenção). O modelo do cartão não traz o nome (ele ia no cartão): entra em negrito no topo.
        if (jid.endsWith("@g.us") && img != null && img.matches("(?i)^https?://.*")) {
            String url = Texto.str(card.get("url")), titulo = Texto.str(card.get("title"));
            String corpo = url != null && !texto.contains(url) ? texto.stripTrailing() + "\n" + url : texto;
            if (titulo != null && !titulo.isBlank() && !corpo.contains(titulo.strip())) corpo = "*" + titulo.strip() + "*\n\n" + corpo;
            if (enviaFotoGrupo(s, api, jid, corpo, img)) return;
        }
        enviaCartaoDireto(s, api, jid, texto, card);
    }

    /** Serviço de mídia da biblioteca (campo privado): sobe arquivos criptografados sem passar pelo FFmpeg nativo. */
    private static com.github.auties00.cobalt.media.MediaConnectionService conexaoMidia(LinkedWhatsAppClient api) throws IllegalAccessException {
        Object conn = null;
        for (Class<?> c = api.getClass(); c != null && conn == null; c = c.getSuperclass()) {
            try { java.lang.reflect.Field f = c.getDeclaredField("mediaConnectionService"); f.setAccessible(true); conn = f.get(api); }
            catch (NoSuchFieldException ignorado) { }
        }
        if (!(conn instanceof com.github.auties00.cobalt.media.MediaConnectionService mcs)) throw new IllegalStateException("conexão de mídia indisponível");
        return mcs;
    }

    /**
     * Oferta no estilo link (pedido do usuário em 2026-12-10, em teste no grupo 6): cartão de pré-visualização com a
     * imagem GRANDE em cima do texto, como quando se cola um link no celular. Além da miniatura embutida (que aparece
     * na hora), sobe a "miniatura em alta" (caminho thumbnail-link do WhatsApp); sem ela o cartão só mostra a foto
     * pequena do lado. Se a imagem não subir, vai o cartão com a miniatura embutida (nada saiu antes disso).
     * Erro/demora no envio em si propaga, sem plano B (a oferta pode ter saído e duplicaria).
     */
    public void enviaCartaoLink(String jid, String texto, Map<String, Object> card, String imageUrl, boolean grande, String via) throws Exception {
        WaSessao s = via(jid, via);
        LinkedWhatsAppClient api = s.api();
        Map<String, Object> c = card == null ? new LinkedHashMap<>() : new LinkedHashMap<>(card);
        if (c.get("url") == null) c.put("url", primeiroLink(texto));
        if (c.get("imageUrl") == null && imageUrl != null) c.put("imageUrl", imageUrl);
        if (c.get("title") == null) c.put("title", texto.lines().filter(l -> l.matches(".*\\p{L}.*")).findFirst().orElse("Oferta").replaceAll("[*_~]", "").trim());
        String url = Texto.str(c.get("url")), title = Texto.str(c.get("title")), desc = Texto.str(c.get("description")), img = Texto.str(c.get("imageUrl"));
        if (url == null || img == null || !img.matches("(?i)^https?://.*") || jid.endsWith("@newsletter")) { enviaTexto(jid, texto, img, via); return; }
        String body = !texto.contains(url) ? texto.stripTrailing() + "\n" + url : texto;
        ExtendedTextMessageBuilder b = new ExtendedTextMessageBuilder().text(body).matchedText(url).description(desc == null ? "" : desc);
        if (title != null) b.title(title);
        byte[] alta = null;
        int w = 0, h = 0;
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(Midia.baixa(img).bytes()));
            if (src == null) throw new IllegalStateException("formato de imagem que o Java não lê");
            // 720 px e JPEG 0,85: tamanho que o próprio WhatsApp usa na prévia em alta; nítido e leve.
            double esc = Math.min(1.0, 720.0 / Math.max(src.getWidth(), src.getHeight()));
            w = Math.max(1, (int) Math.round(src.getWidth() * esc)); h = Math.max(1, (int) Math.round(src.getHeight() * esc));
            BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = dst.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(src, 0, 0, w, h, null);
            g.dispose();
            alta = Midia.jpeg(dst, 0.85f);
            b.jpegThumbnail(Midia.miniatura(alta, 300));
        } catch (Exception e) {
            s.log("Cartão sem foto (não consegui preparar a imagem): " + e.getMessage());
        }
        ExtendedTextMessage msg = b.build();
        if (alta != null && grande) {
            try {
                if (!conexaoMidia(api).upload(msg, new com.github.auties00.cobalt.media.MediaPayload.OfBytes(alta)) || msg.mediaKey().isEmpty() || msg.thumbnailDirectPath().isEmpty())
                    throw new IllegalStateException("a imagem não subiu para o WhatsApp");
                msg.setThumbnailWidth(w);
                msg.setThumbnailHeight(h);
                if (msg.mediaKeyTimestamp().isEmpty()) msg.setMediaKeyTimestamp(Instant.now());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                // Limpa o que a subida tenha deixado pela metade: cartão vai só com a miniatura embutida.
                msg.setThumbnailDirectPath(null); msg.setThumbnailSha256(null); msg.setThumbnailEncSha256(null); msg.setMediaKey(null); msg.setMediaKeyTimestamp(null);
                s.log("Cartão com foto pequena (a imagem grande não subiu): " + e.getMessage());
                log.warn("[cartão] imagem grande não subiu para {}: {}", jid, e.toString());
            }
        }
        enviaComPrazo(() -> api.sendMessage(destino(api, jid), LinkedMessageContainer.of(msg)), 60);
    }

    /**
     * Grupo: oferta como foto com legenda (foto grande no grupo). A foto é convertida em Java (JPEG de até 1280 px)
     * e sobe pelo envio criptografado da própria biblioteca, sem o "uploadMedia" dela, que passa pelo FFmpeg nativo
     * (derrubou o Java em 2026-11-05). Devolve false se a foto não deu para preparar/subir (nada saiu: quem chamou
     * manda o cartão). Erro/demora no envio em si propaga, sem plano B (a oferta pode ter saído e duplicaria).
     */
    private boolean enviaFotoGrupo(WaSessao s, LinkedWhatsAppClient api, String jid, String legenda, String imageUrl) throws Exception {
        ImageMessage img;
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(Midia.baixa(imageUrl).bytes()));
            if (src == null) throw new IllegalStateException("formato de imagem que o Java não lê");
            // 1080 px e JPEG 0,8 (pedido do usuário em 2026-12-10: foto aparecer logo): arquivo mais leve, baixa
            // rápido até no 4G fraco, sem perda visível no celular.
            double esc = Math.min(1.0, 1080.0 / Math.max(src.getWidth(), src.getHeight()));
            int w = Math.max(1, (int) Math.round(src.getWidth() * esc)), h = Math.max(1, (int) Math.round(src.getHeight() * esc));
            BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = dst.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(src, 0, 0, w, h, null);
            g.dispose();
            byte[] dados = Midia.jpeg(dst, 0.8f);
            // Prévia que aparece antes de baixar: 200 px em vez de 100, para o produto ser reconhecível
            // para quem está com o download automático desligado.
            img = new ImageMessageBuilder().mimetype("image/jpeg").caption(legenda).width(w).height(h)
                    .jpegThumbnail(Midia.miniatura(dados, 200)).build();
            if (!conexaoMidia(api).upload(img, new com.github.auties00.cobalt.media.MediaPayload.OfBytes(dados)) || img.mediaKey().isEmpty() || img.mediaDirectPath().isEmpty())
                throw new IllegalStateException("a foto não subiu para o WhatsApp");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            s.log("Grupo sem foto grande (não consegui preparar/subir a imagem), vai o cartão: " + e.getMessage());
            log.warn("[grupo] foto não preparada para {}: {}", jid, e.toString());
            return false;
        }
        final ImageMessage pronta = img;
        enviaComPrazo(() -> api.sendMessage(destino(api, jid), LinkedMessageContainer.of(pronta)), 60);
        return true;
    }

    /**
     * Canal do WhatsApp: oferta como foto com legenda. A foto é convertida em Java (ImageIO) e subida direto no
     * servidor de mídia do WhatsApp, no caminho de canal (sem criptografia, devolve o "handle"); assim não passa
     * pelo FFmpeg nativo da biblioteca (que derrubou o Java). Devolve false se a foto não deu para preparar/subir
     * ou se o canal recusou a foto (nada foi publicado: quem chamou manda só o texto). Erro/demora no envio em si
     * propaga, sem reenviar em texto (a oferta pode ter saído e duplicaria no canal).
     */
    private boolean enviaFotoCanal(WaSessao s, LinkedWhatsAppClient api, String jid, String legenda, String imageUrl) throws Exception {
        com.github.auties00.cobalt.wire.linked.newsletter.NewsletterMessageInfo info;
        try {
            Midia.Imagem orig = Midia.baixa(imageUrl);
            byte[] dados = orig.bytes();
            String mime = orig.mime();
            try { // JPEG de no máximo 1280 px (Java puro); formato que o Java não lê (webp) vai como veio
                BufferedImage src = ImageIO.read(new ByteArrayInputStream(dados));
                if (src != null) {
                    double esc = Math.min(1.0, 1280.0 / Math.max(src.getWidth(), src.getHeight()));
                    int w = Math.max(1, (int) Math.round(src.getWidth() * esc)), h = Math.max(1, (int) Math.round(src.getHeight() * esc));
                    BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                    java.awt.Graphics2D g = dst.createGraphics();
                    g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.setColor(java.awt.Color.WHITE);
                    g.fillRect(0, 0, w, h);
                    g.drawImage(src, 0, 0, w, h, null);
                    g.dispose();
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                    ImageIO.write(dst, "jpg", out);
                    dados = out.toByteArray();
                    mime = "image/jpeg";
                }
            } catch (Exception ignorado) { }
            byte[] sha = java.security.MessageDigest.getInstance("SHA-256").digest(dados);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(sha); // base64 "de upload": url-safe, sem '='

            // Servidor de mídia: autorização e endereços vêm da conexão de mídia da biblioteca (campo privado).
            Object conn = null;
            for (Class<?> c = api.getClass(); c != null && conn == null; c = c.getSuperclass()) {
                try { java.lang.reflect.Field f = c.getDeclaredField("mediaConnectionService"); f.setAccessible(true); conn = f.get(api); }
                catch (NoSuchFieldException ignorado) { }
            }
            if (!(conn instanceof com.github.auties00.cobalt.media.MediaConnectionService mcs)) throw new IllegalStateException("conexão de mídia indisponível");
            String auth = java.net.URLEncoder.encode(mcs.auth(), java.nio.charset.StandardCharsets.UTF_8);
            List<String> hosts = new ArrayList<>();
            mcs.hosts().forEach(x -> { if (x.hostname() != null && !hosts.contains(x.hostname())) hosts.add(x.hostname()); });
            if (hosts.isEmpty()) hosts.add("mmg.whatsapp.net");
            var http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(15)).build();
            final byte[] corpo = dados;
            Map<String, Object> r = null;
            String ultimoErro = "";
            for (String host : hosts) {
                String up = "https://" + host + "/newsletter/newsletter-image/" + token + "?auth=" + auth + "&token=" + token + "&server_thumb_gen=1";
                try {
                    var resp = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(up)).timeout(java.time.Duration.ofSeconds(60))
                                    .header("Content-Type", "application/octet-stream").header("Origin", "https://web.whatsapp.com")
                                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(corpo)).build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
                    Map<String, Object> j = null;
                    try { j = Texto.mapa(Http.JSON.readValue(resp.body(), Object.class)); } catch (Exception ignorado) { }
                    if (resp.statusCode() / 100 == 2 && j != null && j.get("direct_path") != null) { r = j; break; }
                    String e = "HTTP " + resp.statusCode() + " " + resp.body();
                    ultimoErro = e.substring(0, Math.min(200, e.length()));
                } catch (java.io.IOException e) { ultimoErro = e.getMessage(); }
            }
            if (r == null) throw new IllegalStateException("a foto não subiu para o canal: " + ultimoErro);
            String handle = r.get("handle") == null ? null : String.valueOf(r.get("handle"));
            Map<String, Object> ti = Texto.mapa(r.get("thumbnail_info"));
            String thumbPath = Texto.str(ti.get("thumbnail_direct_path")), thumbSha = Texto.str(ti.get("thumbnail_sha256"));
            // Como o WhatsApp Web: só caminho direto, sha e a miniatura gerada pelo servidor. Com "url" o canal recusa (erro 479).
            ImageMessage img = new ImageMessageBuilder()
                    .mimetype(mime).caption(legenda).mediaSha256(sha).mediaSize((long) dados.length)
                    .mediaDirectPath(Texto.str(r.get("direct_path"))).build();
            if (thumbPath != null) img.setThumbnailDirectPath(thumbPath);
            if (thumbSha != null) img.setThumbnailSha256(Base64.getDecoder().decode(thumbSha));
            Jid canal = Jid.of(jid);
            Newsletter n = api.store().chatStore().findNewsletterByJid(canal).orElse(null);
            int serverId = n == null ? 0 : n.newestMessage().map(m -> m.serverId()).orElse(0);
            var key = new com.github.auties00.cobalt.wire.core.message.MessageKeyBuilder()
                    .id(com.github.auties00.cobalt.message.send.id.MessageIdGenerator.generate(
                            com.github.auties00.cobalt.message.send.id.MessageIdVersion.V2, api.store().accountStore().jid().orElseThrow()))
                    .parentJid(canal).fromMe(true).build();
            info = new com.github.auties00.cobalt.wire.linked.newsletter.NewsletterMessageInfoBuilder()
                    .key(key).serverId(serverId).timestamp(Instant.now()).message(LinkedMessageContainer.of(img))
                    .status(com.github.auties00.cobalt.wire.core.message.MessageStatus.PENDING).build();
            if (handle != null) info.setMediaHandle(handle);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            // Falhou antes do envio (foto, upload): nada saiu, quem chamou manda só o texto.
            s.log("Canal sem foto (não consegui preparar/subir a imagem): " + e.getMessage());
            log.warn("[canal] foto não preparada para {}: {}", jid, e.toString());
            return false;
        }
        // Daqui em diante, erro propaga (a oferta pode ter saído; não reenviar em texto).
        // Pelo serviço de mensagens (campo privado) para ler a resposta do canal: recusa (ex.: erro 479) não publica nada.
        final var pronta = info;
        Object ms = null;
        for (Class<?> c = api.getClass(); c != null && ms == null; c = c.getSuperclass()) {
            try { java.lang.reflect.Field f = c.getDeclaredField("messageService"); f.setAccessible(true); ms = f.get(api); }
            catch (NoSuchFieldException | RuntimeException ignorado) { }
        }
        if (!(ms instanceof com.github.auties00.cobalt.message.MessageService servico)) {
            enviaComPrazo(() -> { api.sendMessage(pronta); return null; }, 60);
            return true;
        }
        com.github.auties00.cobalt.ack.AckResult[] ack = new com.github.auties00.cobalt.ack.AckResult[1];
        enviaComPrazo(() -> { ack[0] = servico.send(pronta); return null; }, 60);
        if (ack[0] != null && ack[0].error().isPresent()) {
            s.log("O canal recusou a foto (erro " + ack[0].error().getAsInt() + "), vai só o texto.");
            log.warn("[canal] foto recusada em {}: erro {}", jid, ack[0].error().getAsInt());
            return false;
        }
        return true;
    }

    // ---------- canais do WhatsApp (newsletter) ----------

    public record Canal(String id, String name, String description, long followers, String invite, String role, String session, boolean canPost) {}

    private Canal canalDe(Newsletter n, String sessao, String invite) {
        String role = n.viewerMetadata().map(v -> v.role().name()).orElse("GUEST");
        boolean pode = role.equals("OWNER") || role.equals("ADMIN");
        var md = n.metadata();
        String nome = md.flatMap(m -> m.name()).map(x -> x.text()).orElse("Canal do WhatsApp");
        String desc = md.flatMap(m -> m.description()).map(x -> x.text()).orElse("");
        long seg = md.map(m -> m.subscribersCount().orElse(0)).orElse(0L);
        return new Canal(n.jid().toString(), nome, desc, seg, md.flatMap(m -> m.invite()).orElse(invite), role, pode ? sessao : null, pode);
    }

    /**
     * Canal pelo link (whatsapp.com/channel/CODIGO) ou pelo endereço ...@newsletter. Só dono ou admin publica:
     * procura entre os números conectados um que seja dono/admin e grava esse número como o que manda para o canal.
     */
    public Canal canal(String entrada) throws Exception {
        String s = entrada.trim();
        String jid = null, invite = null;
        Matcher m = Pattern.compile("channel/([A-Za-z0-9_-]{10,})").matcher(s);
        if (s.endsWith("@newsletter")) jid = s;
        else if (m.find()) invite = m.group(1);
        else if (s.matches("[A-Za-z0-9_-]{10,}")) invite = s;
        else throw new IllegalStateException("Não reconheci esse link. Copie o link do canal no WhatsApp (abra o canal → nome do canal → Encaminhar link / Copiar link). Ele fica assim: https://whatsapp.com/channel/0029Va...");
        List<WaSessao> on = servico().stream().filter(x -> "connected".equals(x.status)).toList();
        if (on.isEmpty()) throw new IllegalStateException(NAO_CONECTADO);
        Canal achado = null;
        String ultimoErro = "";
        for (WaSessao x : on) {
            try {
                LinkedWhatsAppClient api = x.api();
                Newsletter n = null;
                if (jid != null) {
                    final String j = jid;
                    n = comPrazo(() -> api.queryNewsletter(Jid.of(j), NewsletterViewerRole.GUEST), 30).orElse(null);
                } else {
                    // A conta recebe do WhatsApp os canais que segue/administra; acha o do link pelo código de convite.
                    try { comPrazo(() -> { api.refreshNewsletters(); return null; }, 30); } catch (Exception ignorado) { }
                    final String code = invite;
                    n = api.store().chatStore().newsletters().stream().filter(nl -> nl.metadata().flatMap(md -> md.invite()).map(code::equals).orElse(false)).findFirst().orElse(null);
                }
                if (n == null) continue;
                Canal c = canalDe(n, x.id, invite);
                if (c.canPost()) { achado = c; break; }
                if (achado == null) achado = c;
            } catch (Exception e) { ultimoErro = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
        }
        if (achado == null) {
            throw new IllegalStateException(invite != null
                    ? "Não encontrei esse canal nos números conectados" + (ultimoErro.isEmpty() ? "" : " (" + ultimoErro + ")") + ". O número do robô precisa seguir ou administrar o canal: abra o link no celular desse número e toque em Seguir, depois tente de novo."
                    : "Não encontrei esse canal no WhatsApp" + (ultimoErro.isEmpty() ? "" : " (" + ultimoErro + ")") + ". Confira se o endereço está certo e se o canal ainda existe.");
        }
        if (achado.session() != null) lembra(achado.id(), achado.session());
        return achado;
    }

    // ---------- mensagens recebidas ----------

    /** Mensagem recebida no privado (grupos, status e as próprias ficam de fora). text vazio = áudio, foto... (media diz o quê). */
    public record Recebida(String jid, String phone, String name, String text, String media, Instant at, String session) {}

    public void aoReceber(Consumer<Recebida> c) { ouvintesMensagem.add(c); }

    void recebeu(WaSessao s, MessageInfo mi) {
        if (!(mi instanceof ChatMessageInfo info)) return;
        try {
            Jid chat = info.key().parentJid().orElse(null);
            if (chat == null) return;
            String chatId = chat.withoutData().toString();
            // Entradas e saídas dos grupos chegam como mensagens de sistema.
            if (chat.hasGroupOrCommunityServer()) { entradaSaida(chatId, info); return; }
            if (info.key().fromMe() || s.descartavel()) return;
            if (!(chat.hasUserServer() || chat.hasLidServer())) return;
            Instant at = info.timestamp().orElse(Instant.now());
            if (Instant.now().toEpochMilli() - at.toEpochMilli() > 5 * 60_000) return; // sincronização antiga não dispara resposta
            Object content = info.message().content();
            String text = textoDe(content);
            String media = text.isEmpty() ? midia(content) : null;
            if (text.isEmpty() && media == null) return;
            String phone;
            try { phone = telefone(s.api(), chat); } catch (Exception e) { phone = chat.hasUserServer() ? chat.user() : null; }
            lembra(chatId, s.id);
            Recebida r = new Recebida(chatId, phone, info.pushName().orElse(null), text, media, at, s.id);
            for (Consumer<Recebida> c : ouvintesMensagem) Thread.startVirtualThread(() -> { try { c.accept(r); } catch (RuntimeException e) { log.error("[whatsapp] mensagem recebida: {}", e.getMessage()); } });
        } catch (RuntimeException e) {
            log.warn("[whatsapp] não consegui tratar uma mensagem recebida: {}", e.getMessage());
        }
    }

    /** Texto da mensagem: texto simples, texto com prévia ou legenda de foto/vídeo. */
    private static String textoDe(Object content) {
        if (content == null) return "";
        if (content instanceof ExtendedTextMessage t) return t.text().orElse("").trim();
        if (content instanceof ImageMessage i) return i.caption().orElse("").trim();
        for (String metodo : List.of("text", "caption", "conversation")) {
            try {
                Object v = content.getClass().getMethod(metodo).invoke(content);
                if (v instanceof Optional<?> o) v = o.orElse(null);
                if (v instanceof String str) return str.trim();
            } catch (ReflectiveOperationException ignorado) { }
        }
        return "";
    }

    private static String midia(Object content) {
        if (content == null) return null;
        String n = content.getClass().getSimpleName();
        if (n.startsWith("Audio")) return "audio";
        if (n.startsWith("Image")) return "image";
        if (n.startsWith("Video")) return "video";
        if (n.startsWith("Sticker")) return "sticker";
        if (n.startsWith("Document")) return "document";
        if (n.startsWith("Contact")) return "contact";
        if (n.contains("Location")) return "location";
        return null;
    }

    /** "fulano entrou usando o link", "saiu", "removeu": vira GroupMemberEvent (quadro de entradas por dia/semana). */
    private void entradaSaida(String groupId, ChatMessageInfo info) {
        var stub = info.messageStubType().orElse(null);
        if (stub == null) return;
        String autor = info.senderJid().map(Jid::user).orElse(null);
        List<String> membros = info.messageStubParameters();
        boolean proprio = autor != null && membros.stream().anyMatch(j -> nu(j).equals(autor));
        String kind = switch (stub.name()) {
            case "GROUP_PARTICIPANT_INVITE", "GROUP_PARTICIPANT_ADD_REQUEST_JOIN", "GROUP_PARTICIPANT_LINKED_GROUP_JOIN", "GROUP_PARTICIPANT_ACCEPT" -> "LINK";
            case "GROUP_PARTICIPANT_ADD" -> proprio || autor == null ? "LINK" : "ADDED";
            case "GROUP_PARTICIPANT_LEAVE" -> "LEFT";
            case "GROUP_PARTICIPANT_REMOVE" -> proprio ? "LEFT" : "REMOVED";
            default -> null;
        };
        if (kind == null) return;
        registraMovimento(groupId, membros, kind, info.timestamp().orElse(Instant.now()));
    }

    /**
     * Aviso de grupo do WhatsApp ("w:gp2"): &lt;add&gt; (entrou pelo link ou foi adicionado), &lt;remove&gt;/&lt;leave&gt;
     * (saiu ou foi removido), cada um com &lt;participant jid=...&gt;. Mesmas regras da mensagem de sistema acima.
     * Vários números no mesmo grupo recebem o mesmo aviso: o banco ignora a repetição (groupId, member, kind, at).
     */
    void avisoGrupo(WaSessao s, com.github.auties00.cobalt.stanza.model.Stanza st) {
        try {
            if (!"notification".equals(st.description()) || !"w:gp2".equals(st.getAttributeAsString("type", ""))) return;
            String groupId = st.getAttributeAsJid("from").map(j -> j.withoutData().toString()).orElse("");
            if (!groupId.endsWith("@g.us")) return;
            String autor = st.getAttributeAsJid("participant").map(j -> j.withoutData().toString()).orElse(null);
            long t = st.getAttributeAsLong("t", 0L);
            Instant at = t > 0 ? Instant.ofEpochSecond(t) : Instant.now();
            for (com.github.auties00.cobalt.stanza.model.Stanza acao : st.children()) {
                String tag = acao.description();
                if (!"add".equals(tag) && !"remove".equals(tag) && !"leave".equals(tag)) continue;
                List<String> membros = acao.streamChildren("participant")
                        .map(p -> p.getAttributeAsJid("jid").map(j -> j.withoutData().toString()).orElse(null))
                        .filter(Objects::nonNull).toList();
                if (membros.isEmpty()) continue;
                boolean proprio = autor == null || membros.contains(autor);
                String reason = acao.getAttributeAsString("reason", "");
                String kind = "add".equals(tag)
                        ? (proprio || reason.equals("invite") || reason.contains("link") ? "LINK" : "ADDED")
                        : ("leave".equals(tag) || proprio ? "LEFT" : "REMOVED");
                registraMovimento(groupId, membros, kind, at);
            }
        } catch (RuntimeException e) {
            log.warn("[whatsapp] aviso de grupo: {}", e.getMessage());
        }
    }

    private void registraMovimento(String groupId, List<String> membros, String kind, Instant at) {
        for (String m : membros) {
            try {
                db.executa("""
                        INSERT INTO "GroupMemberEvent" (id, "groupId", "groupName", member, kind, at) VALUES (:p0, :p1, :p2, :p3, :p4, :p5)
                        ON CONFLICT ("groupId", member, kind, at) DO NOTHING""", br.ofertasdahora.util.Cuid.novo(), groupId, nomesGrupos.get(groupId), m, kind, at);
            } catch (RuntimeException e) { log.warn("[whatsapp] entrada/saída de grupo: {}", e.getMessage()); }
        }
        for (Consumer<Movimento> c : ouvintesGrupo) Thread.startVirtualThread(() -> { for (String m : membros) { try { c.accept(new Movimento(groupId, m, kind, at)); } catch (RuntimeException ignorado) { } } });
    }

    public record Movimento(String groupId, String member, String kind, Instant at) {}

    public void aoMovimentoDeGrupo(Consumer<Movimento> c) { ouvintesGrupo.add(c); }

    /** Telefone de um membro (vem como telefone ou @lid); null se nenhuma conta conectada souber. */
    public String telefoneDoMembro(String jid) {
        Jid j;
        try { j = Jid.of(jid); } catch (RuntimeException e) { return null; }
        for (WaSessao s : conectadas()) {
            try { String t = telefone(s.api(), j); if (t != null) return t; } catch (Exception ignorado) { }
        }
        return null;
    }

    /** Sessão por id (para quem precisa do cliente direto). */
    public WaSessao sessaoPorId(String id) { return sessoes.get(id); }

    public Path pasta() { return base; }
}
