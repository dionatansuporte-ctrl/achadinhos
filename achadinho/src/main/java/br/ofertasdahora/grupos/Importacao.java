package br.ofertasdahora.grupos;

import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.WaSessao;
import br.ofertasdahora.whatsapp.WhatsApp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Importação de contatos de um grupo (ou de uma planilha) para outro. Roda em segundo plano, em lotes pequenos e com
 * pausa: adicionar muita gente de uma vez é o jeito mais rápido de o número ser bloqueado. Limite por dia por número,
 * quem já foi adicionado nunca é adicionado de novo, espera a conexão firmar (1 h após parear, 5 min após reconectar),
 * pausa se o WhatsApp remover o aparelho. Quem a privacidade barrou recebe o link de convite no privado (25–45 s entre um e outro).
 * O estado fica nos mesmos arquivos do sistema antigo (apps\api\.cache), para continuar de onde parou.
 */
@Service
public class Importacao {
    private static final Logger log = LoggerFactory.getLogger(Importacao.class);
    private static final long AQUECE_PAREAR = 60 * 60_000L, AQUECE_CONECTAR = 5 * 60_000L;
    private static final String REMOVIDO = "O WhatsApp removeu o aparelho enquanto esta importação rodava (sinal de que achou as adições rápidas demais). Pausei por segurança: espere algumas horas e continue com um limite por dia menor.";
    private static final ZoneId SP = ZoneId.of("America/Sao_Paulo");

    private final WhatsApp wa;
    private final Path cache = DotEnv.raiz().resolve("../apps/api/.cache").normalize();
    private final Path arqImportacoes = cache.resolve("group-copies.json"), arqContagem = cache.resolve("group-adds.json"), arqAdicionados = cache.resolve("group-added.json");
    private final Map<String, Map<String, Object>> entradas = new ConcurrentHashMap<>(); // toId → {job, rest, inviteText}

    public Importacao(WhatsApp wa) { this.wa = wa; }

    // ---------- arquivos ----------

    private synchronized Object le(Path p, Object padrao) {
        for (Path f : List.of(p, p.resolveSibling(p.getFileName() + ".bak"))) {
            try { if (Files.isRegularFile(f)) return Http.JSON.readValue(Files.readString(f), Object.class); } catch (Exception ignorado) { }
        }
        return padrao;
    }

    private synchronized void grava(Path p, Object dados) {
        try {
            Files.createDirectories(p.getParent());
            Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
            Files.writeString(tmp, Http.JSON.writeValueAsString(dados));
            if (Files.exists(p)) Files.copy(p, p.resolveSibling(p.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) { log.warn("[importação] não salvou {}: {}", p.getFileName(), e.getMessage()); }
    }

    /** Cópia profunda do estado (a importação roda em outra thread mexendo nas mesmas listas). Tenta de novo se pegar no meio. */
    private Object copia(Object o) {
        for (int t = 0; ; t++) {
            try { return Http.JSON.readValue(Http.JSON.writeValueAsBytes(o), Object.class); }
            catch (Exception e) { if (t >= 4) throw new IllegalStateException("estado da importação ocupado; tente de novo"); Thread.onSpinWait(); }
        }
    }

    private void salva() {
        try { grava(arqImportacoes, copia(new ArrayList<>(entradas.values()))); }
        catch (RuntimeException e) { log.warn("[importação] não salvou o progresso agora: {}", e.getMessage()); }
    }

    private static String hoje() { return LocalDate.now(SP).toString(); }

    private Map<String, Object> contagens() {
        Map<String, Object> j = Texto.mapa(le(arqContagem, Map.of()));
        if (!hoje().equals(j.get("day"))) return new HashMap<>();
        Map<String, Object> by = Texto.mapa(j.get("by"));
        if (by.isEmpty() && j.get("count") != null) return new HashMap<>(Map.of("principal", j.get("count")));
        return new HashMap<>(by);
    }

    private int adicionadosHoje(String sessao) {
        Map<String, Object> by = contagens();
        if (sessao != null) { Double d = Texto.numero(by.get(sessao)); return d == null ? 0 : d.intValue(); }
        return by.values().stream().mapToInt(v -> { Double d = Texto.numero(v); return d == null ? 0 : d.intValue(); }).sum();
    }

    private void conta(int n, String sessao) {
        Map<String, Object> by = contagens();
        Double d = Texto.numero(by.get(sessao));
        by.put(sessao, (d == null ? 0 : d.intValue()) + n);
        int total = by.values().stream().mapToInt(v -> { Double x = Texto.numero(v); return x == null ? 0 : x.intValue(); }).sum();
        grava(arqContagem, Map.of("day", hoje(), "count", total, "by", by));
    }

    private Set<String> jaAdicionados(String groupId) { return new HashSet<>(Texto.listaTexto(Texto.mapa(le(arqAdicionados, Map.of())).get(groupId))); }

    private void lembraAdicionados(String groupId, List<String> phones) {
        if (phones.isEmpty()) return;
        Map<String, Object> all = new HashMap<>(Texto.mapa(le(arqAdicionados, Map.of())));
        LinkedHashSet<String> s = new LinkedHashSet<>(Texto.listaTexto(all.get(groupId)));
        s.addAll(phones);
        all.put(groupId, new ArrayList<>(s));
        grava(arqAdicionados, all);
    }

    // ---------- tela ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> job(Map<String, Object> e) { return (Map<String, Object>) e.get("job"); }

    @SuppressWarnings("unchecked")
    private static List<String> resto(Map<String, Object> e) { return (List<String>) e.get("rest"); }

    public Map<String, Object> quadro() {
        List<Map<String, Object>> jobs = new ArrayList<>();
        for (Map<String, Object> e : entradas.values()) { Map<String, Object> j = new LinkedHashMap<>(Texto.mapa(copia(job(e)))); j.put("left", resto(e).size()); jobs.add(j); }
        jobs.sort((a, b) -> String.valueOf(b.get("startedAt")).compareTo(String.valueOf(a.get("startedAt"))));
        return Map.of("addedToday", adicionadosHoje(null), "jobs", jobs);
    }

    public Map<String, Object> entrada(String to) {
        Map<String, Object> e = entradas.get(to == null ? "" : to);
        if (e == null) throw new NoSuchElementException("Não achei essa importação. Atualize a página.");
        return e;
    }

    public void para(String to) {
        Map<String, Object> j = job(entrada(to));
        if (!Boolean.TRUE.equals(j.get("running"))) throw new IllegalStateException("Essa importação não está rodando.");
        j.put("stopped", true);
        salva();
    }

    public void ajusta(String to, Integer batch, Integer pauseSec, int dailyLimit) {
        Map<String, Object> j = job(entrada(to));
        if (!Boolean.TRUE.equals(j.get("running")) || Boolean.TRUE.equals(j.get("stopped"))) throw new IllegalStateException("Essa importação não está rodando.");
        j.put("dailyLimit", dailyLimit);
        if (batch != null) j.put("batch", batch);
        if (pauseSec != null) j.put("pauseSec", pauseSec);
        salva();
    }

    /** Número escolhido para adicionar: precisa estar conectado e no grupo. */
    public String confereNumero(String via, String groupId) {
        Map<String, Object> st = wa.estados().stream().filter(s -> via.equals(s.get("id"))).findFirst().orElse(null);
        if (st == null) return "Esse número não está mais conectado. Escolha outro.";
        Map<String, Object> me = Texto.mapa(st.get("me"));
        if (!"connected".equals(st.get("status"))) return "O número +" + (me.get("id") != null ? me.get("id") : via) + " não está conectado agora. Escolha outro ou espere ele voltar.";
        if (!wa.sessoesDoGrupo(groupId).contains(via)) return "O número +" + me.get("id") + " não está nesse grupo. Escolha um número que seja membro (de preferência administrador).";
        return null;
    }

    public synchronized void continua(String to, Integer batch, Integer pauseSec, int dailyLimit, String session) {
        Map<String, Object> e = entrada(to);
        Map<String, Object> j = job(e);
        if (Boolean.TRUE.equals(j.get("running"))) throw new IllegalStateException("Essa importação ainda está rodando.");
        if (session != null && !session.equals(j.get("session"))) {
            String bad = confereNumero(session, (String) j.get("toId"));
            if (bad != null) throw new IllegalStateException(bad);
            j.put("session", session);
            j.put("sessionPhone", Texto.mapa(wa.estado(session).get("me")).get("id"));
        }
        if (Boolean.TRUE.equals(Texto.mapa(j.get("invite")).get("running"))) throw new IllegalStateException("Espere os convites terminarem de sair.");
        if (resto(e).isEmpty()) throw new IllegalStateException("Não falta ninguém para adicionar nessa importação.");
        j.put("dailyLimit", dailyLimit);
        if (batch != null) j.put("batch", batch);
        if (pauseSec != null) j.put("pauseSec", pauseSec);
        j.put("stopped", false); j.put("error", null); j.put("finishedAt", null); j.put("running", true);
        roda(e);
    }

    public void tira(String to) {
        Map<String, Object> e = entrada(to);
        Map<String, Object> j = job(e);
        if (Boolean.TRUE.equals(j.get("running")) || Boolean.TRUE.equals(Texto.mapa(j.get("invite")).get("running"))) throw new IllegalStateException("Pare a importação antes de tirar da lista.");
        entradas.remove(to);
        salva();
    }

    /** Começa uma importação (origem: outro grupo ou lista de telefones). */
    public synchronized void comeca(String from, List<String> phones, String fileName, String to, int batch, int pauseSec, int dailyLimit, String inviteText, String session) throws Exception {
        Map<String, Object> old = entradas.get(to);
        if (old != null && Boolean.TRUE.equals(job(old).get("running"))) throw new IllegalStateException("Já existe uma importação rodando para \"" + job(old).get("toName") + "\". Pare ela antes ou escolha outro grupo.");
        if (old != null && Boolean.TRUE.equals(Texto.mapa(job(old).get("invite")).get("running"))) throw new IllegalStateException("Os convites da importação de \"" + job(old).get("toName") + "\" ainda estão saindo. Espere terminar.");
        if (session != null) { String bad = confereNumero(session, to); if (bad != null) throw new IllegalStateException(bad); }
        Map<String, Object> dst = wa.membros(to, session);
        String srcName; List<String> srcPhones; int noPhone = 0;
        if (from != null) {
            Map<String, Object> src = wa.membros(from, session != null && wa.sessoesDoGrupo(from).contains(session) ? session : null);
            srcName = String.valueOf(src.get("name"));
            srcPhones = new ArrayList<>();
            for (Object o : Texto.lista(src.get("members"))) { if (o instanceof WhatsApp.Membro m) { if (m.phone() != null) srcPhones.add(m.phone()); else noPhone++; } }
        } else {
            srcName = "arquivo " + (fileName == null || fileName.isBlank() ? "CSV" : fileName);
            srcPhones = new ArrayList<>(new LinkedHashSet<>(phones));
        }
        Set<String> noDestino = new HashSet<>();
        for (Object o : Texto.lista(dst.get("members"))) if (o instanceof WhatsApp.Membro m) noDestino.add(m.phone() != null ? m.phone() : m.jid());
        Set<String> antes = jaAdicionados(to);
        List<String> novos = srcPhones.stream().filter(p -> !noDestino.contains(p)).toList();
        List<String> todo = new ArrayList<>(novos.stream().filter(p -> !antes.contains(p)).map(p -> p + "@s.whatsapp.net").toList());
        Collections.shuffle(todo); // ordem embaralhada: adicionar na sequência da planilha é padrão de robô
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("fromName", srcName); j.put("toId", to); j.put("toName", dst.get("name")); j.put("invite", null); j.put("autoInvite", inviteText != null);
        j.put("batch", batch); j.put("pauseSec", pauseSec); j.put("dailyLimit", dailyLimit); j.put("waitingUntil", null); j.put("waitingConnection", false); j.put("warmingUntil", null);
        j.put("stopped", false); j.put("total", todo.size()); j.put("done", 0); j.put("added", 0); j.put("already", srcPhones.size() - novos.size());
        j.put("privacy", new ArrayList<String>()); j.put("failed", new ArrayList<String>()); j.put("failReasons", new LinkedHashMap<String, String>());
        j.put("skippedBefore", novos.size() - todo.size()); j.put("noPhone", noPhone); j.put("running", !todo.isEmpty()); j.put("error", null);
        j.put("startedAt", Instant.now().toString()); j.put("finishedAt", todo.isEmpty() ? Instant.now().toString() : null);
        j.put("session", session); j.put("sessionPhone", session == null ? null : Texto.mapa(wa.estado(session).get("me")).get("id")); j.put("tempContacts", false);
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("job", j); e.put("rest", todo); if (inviteText != null) e.put("inviteText", inviteText);
        entradas.put(to, e);
        salva();
        if (!todo.isEmpty()) roda(e);
    }

    // ---------- execução ----------

    private static int inteiro(Object v, int padrao) { Double d = Texto.numero(v); return d == null ? padrao : d.intValue(); }

    private void roda(Map<String, Object> e) {
        Map<String, Object> j = job(e);
        long inicio = System.currentTimeMillis();
        salva();
        Thread.startVirtualThread(() -> {
            try {
                while (!resto(e).isEmpty() && !Boolean.TRUE.equals(j.get("stopped")) && entradas.get(j.get("toId")) == e) {
                    String fixo = (String) j.get("session");
                    if (fixo != null && !wa.existe(fixo)) throw new IllegalStateException("O número +" + (j.get("sessionPhone") != null ? j.get("sessionPhone") : fixo) + " escolhido para esta importação foi desconectado. Continue de onde parou escolhendo outro número.");
                    String waId = fixo != null ? fixo : wa.paraJid((String) j.get("toId")).id;
                    int sobra = inteiro(j.get("dailyLimit"), 50) - adicionadosHoje(waId);
                    if (sobra <= 0) {
                        Instant meiaNoite = LocalDate.now(SP).plusDays(1).atStartOfDay(SP).toInstant().plusSeconds(5);
                        j.put("waitingUntil", meiaNoite.toString()); salva();
                        espera(Duration.between(Instant.now(), meiaNoite).toMillis(), () -> inteiro(j.get("dailyLimit"), 50) > adicionadosHoje(waId), j);
                        j.put("waitingUntil", null);
                        continue;
                    }
                    Map<String, Object> st = wa.estado(waId);
                    Long removido = st.get("removedAt") instanceof Number n ? n.longValue() : null;
                    if (removido != null && removido > inicio) throw new IllegalStateException(REMOVIDO);
                    if (!"connected".equals(st.get("status"))) {
                        j.put("waitingConnection", true);
                        espera(60_000, () -> "connected".equals(wa.estado(waId).get("status")), j);
                        continue;
                    }
                    j.put("waitingConnection", false);
                    long pareado = st.get("pairedAt") instanceof Number n ? n.longValue() : 0, conectado = st.get("connectedAt") instanceof Number n ? n.longValue() : 0;
                    long pronto = Math.max(pareado + AQUECE_PAREAR, conectado + AQUECE_CONECTAR);
                    if (System.currentTimeMillis() < pronto) {
                        j.put("warmingUntil", Instant.ofEpochMilli(pronto).toString());
                        espera(pronto - System.currentTimeMillis(), () -> !"connected".equals(wa.estado(waId).get("status")), j);
                        j.put("warmingUntil", null);
                        continue;
                    }
                    int tam = 1 + (int) (Math.random() * inteiro(j.get("batch"), 5)); // lote variado
                    List<String> r = resto(e);
                    List<String> lote = new ArrayList<>(r.subList(0, Math.min(Math.min(tam, sobra), r.size())));
                    e.put("rest", new ArrayList<>(r.subList(lote.size(), r.size())));
                    List<WhatsApp.ResultadoAdicao> res;
                    try { res = wa.adiciona((String) j.get("toId"), lote, waId); }
                    catch (WaSessao.NaoConectado x) { List<String> volta = new ArrayList<>(lote); volta.addAll(resto(e)); e.put("rest", volta); espera(5_000, () -> false, j); continue; }
                    catch (Exception x) {
                        List<String> volta = new ArrayList<>(lote); volta.addAll(resto(e)); e.put("rest", volta);
                        conta(lote.size(), waId);
                        String m = String.valueOf(x.getMessage());
                        if (m.matches("(?is).*(not-authorized|forbidden|403).*")) throw new IllegalStateException("Você precisa ser administrador do grupo \"" + j.get("toName") + "\" para adicionar pessoas.");
                        throw x;
                    }
                    conta(lote.size(), waId);
                    lembraAdicionados((String) j.get("toId"), res.stream().filter(x -> "added".equals(x.result()) || "already".equals(x.result())).map(x -> x.jid().split("@")[0]).toList());
                    for (WhatsApp.ResultadoAdicao x : res) {
                        String phone = x.jid().split("@")[0];
                        switch (x.result()) {
                            case "added" -> j.put("added", inteiro(j.get("added"), 0) + 1);
                            case "already" -> j.put("already", inteiro(j.get("already"), 0) + 1);
                            case "privacy" -> lista(j, "privacy").add(phone);
                            default -> { lista(j, "failed").add(phone); Texto.mapa(j.get("failReasons")); motivos(j).put(phone, x.reason() == null ? "erro desconhecido" : x.reason()); }
                        }
                    }
                    j.put("done", inteiro(j.get("done"), 0) + lote.size());
                    salva();
                    if (!resto(e).isEmpty()) espera((long) (inteiro(j.get("pauseSec"), 30) * 1000L * (0.7 + Math.random() * 0.8)), () -> false, j);
                }
            } catch (Exception x) {
                j.put("error", x.getMessage() == null ? x.toString() : x.getMessage());
            } finally {
                String inv = Texto.str(e.get("inviteText"));
                if (inv != null && !lista(j, "privacy").isEmpty() && !Boolean.TRUE.equals(j.get("stopped")) && j.get("error") == null && j.get("invite") == null) {
                    j.put("invite", novoConvite(lista(j, "privacy").size(), true));
                }
                j.put("running", false); j.put("waitingUntil", null); j.put("waitingConnection", false); j.put("warmingUntil", null); j.put("finishedAt", Instant.now().toString());
                salva();
            }
            if (Boolean.TRUE.equals(Texto.mapa(j.get("invite")).get("running"))) {
                String err = convites(j, Texto.str(e.get("inviteText")));
                if (err != null) { Map<String, Object> inv = novoConvite(lista(j, "privacy").size(), false); inv.put("error", err); j.put("invite", inv); salva(); }
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static List<String> lista(Map<String, Object> j, String k) {
        Object v = j.get(k);
        if (!(v instanceof List<?>)) { v = new ArrayList<String>(); j.put(k, v); }
        if (!(v instanceof ArrayList<?>)) { v = new ArrayList<>((List<String>) v); j.put(k, v); }
        return (List<String>) v;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> motivos(Map<String, Object> j) {
        Object v = j.get("failReasons");
        if (!(v instanceof LinkedHashMap<?, ?>)) { v = new LinkedHashMap<>(Texto.mapa(v)); j.put("failReasons", v); }
        return (Map<String, Object>) v;
    }

    private static Map<String, Object> novoConvite(int total, boolean rodando) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total); m.put("sent", 0); m.put("failed", new ArrayList<String>()); m.put("running", rodando); m.put("error", null);
        return m;
    }

    /** Espera em fatias curtas para o "Parar" (e a troca do limite) responder logo. */
    private static void espera(long ms, java.util.function.BooleanSupplier ate, Map<String, Object> j) throws InterruptedException {
        long fim = System.currentTimeMillis() + Math.max(0, ms);
        while (!Boolean.TRUE.equals(j.get("stopped")) && !ate.getAsBoolean() && System.currentTimeMillis() < fim) Thread.sleep(Math.min(5_000, Math.max(1, fim - System.currentTimeMillis())));
    }

    // ---------- convites ----------

    /** Manda o convite pelo botão (depois da importação). */
    public void mandaConvites(String to, String texto) {
        Map<String, Object> e = entrada(to);
        Map<String, Object> j = job(e);
        if (Boolean.TRUE.equals(j.get("running"))) throw new IllegalStateException("Espere a importação terminar para mandar os convites.");
        if (Boolean.TRUE.equals(Texto.mapa(j.get("invite")).get("running"))) throw new IllegalStateException("Os convites já estão sendo enviados.");
        if (lista(j, "privacy").isEmpty()) throw new IllegalArgumentException("Ninguém ficou de fora por privacidade.");
        String err = convites(j, texto);
        if (err != null) throw new IllegalStateException(err);
    }

    /** Começa a mandar o convite em segundo plano; devolve o erro se não deu nem para começar. */
    private String convites(Map<String, Object> j, String modelo) {
        String to = (String) j.get("toId");
        String via = j.get("session") != null ? (String) j.get("session") : wa.paraJid(to).id;
        String link;
        try { link = wa.linkConvite(to, via); }
        catch (Exception x) { String m = String.valueOf(x.getMessage()); return m.matches("(?is).*(not-authorized|forbidden|403).*") ? "Você precisa ser administrador do grupo \"" + j.get("toName") + "\" para pegar o link de convite." : m; }
        String texto = modelo.replace("{link}", link).replace("{grupo}", String.valueOf(j.get("toName")));
        List<String> phones = new ArrayList<>(lista(j, "privacy"));
        Map<String, Object> inv = novoConvite(phones.size(), true);
        j.put("invite", inv);
        salva();
        Thread.startVirtualThread(() -> {
            try {
                for (int i = 0; i < phones.size(); i++) {
                    String p = phones.get(i);
                    try {
                        String jid = wa.resolveTelefone(p, via);
                        if (jid == null) { lista(inv, "failed").add(p); log.info("[convite] +{}: número sem WhatsApp", p); }
                        else { wa.enviaTexto(jid, texto, null, via); inv.put("sent", inteiro(inv.get("sent"), 0) + 1); log.info("[convite] +{}: convite para \"{}\" enviado", p, j.get("toName")); }
                    } catch (WaSessao.NaoConectado x) { throw x; }
                    catch (Exception x) { lista(inv, "failed").add(p); log.info("[convite] +{}: {}", p, x.getMessage()); }
                    if (i + 1 < phones.size()) Thread.sleep(25_000 + (long) (Math.random() * 20_000));
                }
            } catch (Exception x) { inv.put("error", x.getMessage()); }
            finally { inv.put("running", false); salva(); }
        });
        return null;
    }

    /** Ao ligar: carrega as importações salvas e retoma as que estavam rodando. Convites pela metade não são reenviados. */
    @EventListener(ApplicationReadyEvent.class)
    public void carrega() {
        for (Object o : Texto.lista(le(arqImportacoes, List.of()))) {
            Map<String, Object> e = new LinkedHashMap<>(Texto.mapa(o));
            Map<String, Object> j = new LinkedHashMap<>(Texto.mapa(e.get("job")));
            if (j.get("toId") == null || !(e.get("rest") instanceof List<?>)) continue;
            e.put("job", j);
            e.put("rest", new ArrayList<>(Texto.listaTexto(e.get("rest"))));
            if (j.get("startedAt") == null) j.put("startedAt", j.get("finishedAt") != null ? j.get("finishedAt") : Instant.now().toString());
            j.put("waitingUntil", null); j.put("waitingConnection", false); j.put("warmingUntil", null);
            Map<String, Object> inv = Texto.mapa(j.get("invite"));
            if (Boolean.TRUE.equals(inv.get("running"))) { Map<String, Object> n = new LinkedHashMap<>(inv); n.put("running", false); n.put("error", "o sistema foi reiniciado no meio do envio."); j.put("invite", n); }
            entradas.put((String) j.get("toId"), e);
            if (Boolean.TRUE.equals(j.get("running"))) {
                if (Boolean.TRUE.equals(j.get("stopped")) || resto(e).isEmpty()) { j.put("running", false); j.put("finishedAt", Instant.now().toString()); }
                else roda(e);
            }
        }
    }
}
