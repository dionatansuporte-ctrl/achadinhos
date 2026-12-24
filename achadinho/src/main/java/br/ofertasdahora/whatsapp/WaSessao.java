package br.ofertasdahora.whatsapp;

import com.github.auties00.cobalt.client.WhatsAppClient;
import com.github.auties00.cobalt.client.WhatsAppClientDisconnectReason;
import com.github.auties00.cobalt.client.linked.LinkedWhatsAppClient;
import com.github.auties00.cobalt.client.linked.LinkedWhatsAppClientBuilder;
import com.github.auties00.cobalt.client.linked.LinkedWhatsAppClientPasskeyAuthenticator;
import com.github.auties00.cobalt.client.linked.LinkedWhatsAppClientVerificationHandler;
import com.github.auties00.cobalt.store.linked.LinkedWhatsAppStoreFactory;
import com.github.auties00.cobalt.wire.core.jid.Jid;
import com.github.auties00.cobalt.wire.linked.contact.ContactStatus;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

/**
 * Um número de WhatsApp conectado como aparelho pareado (QR code), pela biblioteca Cobalt 0.1.0.
 * Cada número tem a sua pasta em achadinho\dados\whatsapp-v2\<id> (principal, n2..n4, descartavel).
 * Qualquer queda tenta voltar sozinha (2 s, 5 s, 10 s, 30 s e depois a cada 1 min); "sessão encerrada" pelo
 * WhatsApp guarda a pasta ao lado (-encerrada) e pede o QR de novo.
 */
public class WaSessao {
    private static final Logger log = LoggerFactory.getLogger("whatsapp");
    private static final int[] ESPERAS = {2, 5, 10, 30, 60};
    private static final long QR_EXPIRA_MS = 3 * 60_000;

    public final String id;
    private final Path dir;
    private final WhatsApp dono;
    private final ScheduledExecutorService agenda;

    volatile LinkedWhatsAppClient api;
    volatile String status = "disconnected"; // disconnected | connecting | qr | connected
    volatile String qrDataUrl;
    volatile String meId, meName, meLid;
    volatile String lastError;
    volatile Long connectedAt, removedAt;
    volatile boolean manualLogout;
    volatile long qrDesde;
    private volatile int falhas;
    private volatile ScheduledFuture<?> tentativa;
    private final Object trava = new Object();
    final Set<String> grupos = ConcurrentHashMap.newKeySet();
    volatile long gruposEm;

    WaSessao(String id, Path base, WhatsApp dono, ScheduledExecutorService agenda) {
        this.id = id;
        this.dir = base.resolve(id);
        this.dono = dono;
        this.agenda = agenda;
        try {
            Path f = dir.resolve("grupos.txt");
            if (Files.isRegularFile(f)) grupos.addAll(Files.readAllLines(f).stream().filter(s -> !s.isBlank()).toList());
        } catch (IOException ignorado) { }
    }

    public boolean principal() { return WhatsApp.PRINCIPAL.equals(id); }
    public boolean descartavel() { return WhatsApp.DESCARTAVEL.equals(id); }
    void log(String t) { log.info("[whatsapp{}] {}", principal() ? "" : " " + id, t); }

    // ---------- arquivos da sessão ----------

    private Path arquivo(String n) { return dir.resolve(n); }

    private String le(String n) {
        try { Path p = arquivo(n); return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8).trim() : null; } catch (IOException e) { return null; }
    }

    private void grava(String n, String v) {
        try { Files.createDirectories(dir); Files.writeString(arquivo(n), v, StandardCharsets.UTF_8); } catch (IOException ignorado) { }
    }

    /** Já foi pareado (escaneou o QR) e a sessão continua salva? */
    public boolean temSessao() { return le("pareado-em.txt") != null; }

    public Long pareadoEm() { try { String v = le("pareado-em.txt"); return v == null ? null : Long.parseLong(v); } catch (NumberFormatException e) { return null; } }

    public String nomeDesejado() { String v = le("nome-perfil.txt"); return v == null || v.isEmpty() ? null : v; }

    public Map<String, Object> estado() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("main", principal()); m.put("disposable", descartavel()); m.put("status", status); m.put("qr", qrDataUrl);
        if (meId != null) { Map<String, Object> me = new LinkedHashMap<>(); me.put("id", meId); me.put("name", meName); m.put("me", me); } else m.put("me", null);
        m.put("wantedName", nomeDesejado()); m.put("error", lastError); m.put("connectedAt", connectedAt); m.put("pairedAt", pareadoEm()); m.put("removedAt", removedAt);
        m.put("hasSession", temSessao());
        return m;
    }

    // ---------- conexão ----------

    public void conecta() {
        manualLogout = false;
        synchronized (trava) {
            if (tentativa != null) { tentativa.cancel(false); tentativa = null; }
            else if (api != null && !"disconnected".equals(status)) return;
        }
        Thread.startVirtualThread(this::inicia);
    }

    /** QR code entregue como texto: a tela desenha a imagem. */
    private LinkedWhatsAppClientVerificationHandler.Web.QrCode leitorQr() {
        return new LinkedWhatsAppClientVerificationHandler.Web.QrCode() {
            @Override public void handle(String qr) { aoQr(qr); }
            @Override public LinkedWhatsAppClientPasskeyAuthenticator passkeyAuthenticator() { return LinkedWhatsAppClientPasskeyAuthenticator.toQr(WaSessao.this::aoQr); }
        };
    }

    /**
     * O cliente da biblioteca é montado UMA vez e reaproveitado nas reconexões: cada montagem abre o arquivo da
     * sessão (banco H2) e uma montagem nova com a antiga ainda viva dava "Could not open MVStore / file is locked"
     * em todas as tentativas seguintes (2026-11-05). Ele só é descartado em fecha() (desconectar, QR expirado, sessão encerrada).
     */
    private volatile LinkedWhatsAppClient cliente;

    private void inicia() {
        LinkedWhatsAppClient c;
        synchronized (trava) {
            status = "connecting";
            qrDataUrl = null;
            if (cliente == null) {
                try {
                    Files.createDirectories(dir);
                    // Sempre com o leitor de QR: numa sessão já pareada ele só não é usado. (registered() sem leitor
                    // dá "webVerificationHandler cannot be null".)
                    LinkedWhatsAppClientBuilder.Options.Web o = WhatsAppClient.builder().linkedApi()
                            .webClient(LinkedWhatsAppStoreFactory.persistent(dir))
                            .loadLatestOrCreateConnection()
                            .discardHistory()
                            .errorHandler(new WaErros(principal() ? "" : " " + id));
                    LinkedWhatsAppClient novo = o.unregistered(leitorQr());
                    ouvintes(novo);
                    cliente = novo;
                } catch (Exception e) {
                    falhaAoIniciar(e);
                    return;
                }
            }
            c = cliente;
            api = c;
        }
        try { if (!c.isConnected()) c.connect(); }
        catch (Exception e) { if (cliente == c) falhaAoIniciar(e); }
    }

    private void falhaAoIniciar(Throwable e) {
        Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
        lastError = c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
        status = "disconnected";
        api = null;
        reagenda(proximaEspera(), "Falha ao conectar: " + lastError + ".");
    }

    /** Desliga e descarta o cliente (libera o arquivo da sessão). */
    private void fecha() {
        LinkedWhatsAppClient old = cliente;
        cliente = null;
        api = null;
        // Com prazo: numa conexão travada o disconnect() da biblioteca pode não voltar nunca.
        if (old != null) { try { WhatsApp.comPrazo(() -> { old.disconnect(); return null; }, 20); } catch (Exception ignorado) { } }
    }

    private static final long PARADA_MAX_MS = 3 * 60_000;
    private volatile long paradaDesde;

    /**
     * Vigia (a cada minuto). Além do "desconectado com sessão salva", pega a conexão que morreu SEM aviso da
     * biblioteca: em 14/11/2026 o estado ficou "connected" com o cliente fora do ar por 3 dias, nenhum
     * "Conexão caiu" foi registrado e nada religou (as ofertas esperaram 6 h e falharam). Também pega o
     * "connecting" que não sai do lugar. Parada por mais de 3 min: descarta o cliente e conecta do zero.
     */
    void confere() {
        if (manualLogout || !temSessao() || "qr".equals(status)) { paradaDesde = 0; return; }
        synchronized (trava) { if (tentativa != null) { paradaDesde = 0; return; } }
        if ("disconnected".equals(status)) { paradaDesde = 0; log("Estava desconectado com a sessão salva; reconectando."); conecta(); return; }
        LinkedWhatsAppClient c = cliente;
        boolean viva;
        try { viva = "connected".equals(status) && c != null && c.isConnected(); } catch (RuntimeException e) { viva = false; }
        if (viva) { paradaDesde = 0; return; }
        long agora = System.currentTimeMillis();
        if (paradaDesde == 0) { paradaDesde = agora; return; }
        if (agora - paradaDesde < PARADA_MAX_MS) return;
        paradaDesde = 0;
        log("Conexão parada há mais de 3 min sem aviso (estado \"" + status + "\"); religando do zero.");
        fecha();
        status = "disconnected"; connectedAt = null;
        conecta();
    }

    private int proximaEspera() { return ESPERAS[Math.min(falhas++, ESPERAS.length - 1)]; }

    void reagenda(int seg, String porque) {
        if (manualLogout) return;
        synchronized (trava) {
            if (tentativa != null) return;
            status = "connecting";
            log(porque + " Tentando reconectar em " + seg + "s.");
            tentativa = agenda.schedule(() -> { synchronized (trava) { tentativa = null; } if (!manualLogout) Thread.startVirtualThread(this::inicia); }, seg, TimeUnit.SECONDS);
        }
    }

    private void aoQr(String qr) {
        status = "qr";
        if (qrDesde == 0) qrDesde = System.currentTimeMillis();
        try { qrDataUrl = pngDataUrl(qr); } catch (Exception e) { qrDataUrl = null; lastError = "Não consegui desenhar o QR code: " + e.getMessage(); }
        // QR que ninguém escaneou em 3 minutos: para de gerar até clicarem em Conectar de novo.
        if (System.currentTimeMillis() - qrDesde > QR_EXPIRA_MS && !temSessao()) {
            agenda.execute(() -> {
                manualLogout = true;
                fecha();
                status = "disconnected"; qrDataUrl = null; qrDesde = 0;
                lastError = "O QR code expirou. Clique em Conectar para gerar outro.";
            });
        }
    }

    private static String pngDataUrl(String qr) throws Exception {
        BitMatrix m = new QRCodeWriter().encode(qr, BarcodeFormat.QR_CODE, 280, 280, Map.of(EncodeHintType.MARGIN, 1, EncodeHintType.CHARACTER_SET, "UTF-8"));
        BufferedImage img = new BufferedImage(m.getWidth(), m.getHeight(), BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < m.getWidth(); x++) for (int y = 0; y < m.getHeight(); y++) img.setRGB(x, y, m.get(x, y) ? 0x000000 : 0xFFFFFF);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private void ouvintes(LinkedWhatsAppClient c) {
        c.addLoggedInListener(x -> { if (cliente == c) { api = c; aoConectar(c); } });
        c.addDisconnectedListener((x, reason) -> { if (cliente == c) aoCair(reason); });
        c.addNewMessageListener((x, info) -> { if (cliente == c) dono.recebeu(this, info); });
        // Entrou/saiu do grupo: na Cobalt 0.1.0 o aviso só atualiza a lista de membros (não vira mensagem de sistema),
        // então é lido direto do aviso "w:gp2" do WhatsApp. Sem isso nada era gravado desde a troca para o Java.
        c.addNodeReceivedListener((x, st) -> { if (cliente == c) dono.avisoGrupo(this, st); });
    }

    private void aoConectar(LinkedWhatsAppClient c) {
        boolean pareouAgora = qrDesde > 0 || !temSessao();
        status = "connected";
        qrDataUrl = null; qrDesde = 0;
        lastError = null; falhas = 0;
        connectedAt = System.currentTimeMillis();
        if (pareouAgora) grava("pareado-em.txt", String.valueOf(System.currentTimeMillis()));
        // Contorno de defeito da biblioteca (Linkify com índices deslocados: todo link com caminho dava NullPointerException
        // e nenhum texto com link saía). Desliga a prévia automática SÓ no robô; o cartão é montado por nós.
        try { c.store().settingsStore().setDisableLinkPreviews(true); } catch (RuntimeException e) { log("Não consegui desligar a prévia automática: " + e.getMessage()); }
        var conta = c.store().accountStore();
        meId = conta.jid().map(Jid::user).orElseGet(() -> conta.phoneNumber().isPresent() ? String.valueOf(conta.phoneNumber().getAsLong()) : null);
        meLid = conta.lid().map(Jid::user).orElse(null);
        meName = conta.name().orElse(null);
        log("Conectado (+" + meId + ").");
        // O mesmo número pareado em duas sessões só dá "conexão substituída" sem fim: fica só a mais antiga.
        WaSessao gemeo = dono.outraComONumero(this);
        if (gemeo != null) {
            lastError = "O número +" + gemeo.meId + " já estava conectado. Escaneie o QR code com outro número.";
            log(lastError);
            agenda.execute(() -> sai(false));
            return;
        }
        agenda.execute(() -> { try { dono.atualizaGrupos(this); } catch (RuntimeException e) { log("Não consegui ler os grupos: " + e.getMessage()); } });
        agenda.execute(() -> { try { aplicaNome(false); } catch (RuntimeException e) { log("Não consegui trocar o nome do perfil: " + e.getMessage()); } });
    }

    private void aoCair(WhatsAppClientDisconnectReason reason) {
        connectedAt = null;
        if (manualLogout) { status = "disconnected"; return; }
        log("Conexão caiu (" + reason + ").");
        switch (reason) {
            case RECONNECTING -> status = "connecting"; // a biblioteca já está voltando sozinha
            case LOGGED_OUT, BANNED -> {
                removedAt = System.currentTimeMillis();
                String quem = meId != null ? " (+" + meId + ")" : "";
                status = "disconnected"; meId = null; meName = null;
                grupos.clear();
                fecha(); // libera o arquivo da sessão antes de guardar a pasta
                arquiva();
                lastError = reason == WhatsAppClientDisconnectReason.BANNED
                        ? "O WhatsApp bloqueou o número" + quem + ". Isso costuma ser proteção contra spam (por exemplo, adicionar muita gente em grupo). Use outro número ou fale com o suporte do WhatsApp."
                        : "O WhatsApp encerrou a sessão" + quem + " (o aparelho foi desconectado no celular ou o celular ficou muito tempo sem internet). Escaneie o QR code de novo em Canais.";
                log(lastError);
            }
            default -> {
                status = "disconnected"; api = null;
                if (!temSessao() && qrDesde > 0) { lastError = "O QR code expirou. Clique em Conectar para gerar outro."; qrDesde = 0; return; }
                reagenda(proximaEspera(), "Queda de conexão.");
            }
        }
    }

    /** Guarda a sessão encerrada ao lado (em vez de apagar), para dar para investigar se precisar. */
    private void arquiva() {
        Path old = dir.resolveSibling(id + "-encerrada");
        try {
            apaga(old);
            Files.move(dir, old, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) { apaga(dir); }
    }

    static void apaga(Path p) {
        if (!Files.exists(p)) return;
        try (Stream<Path> s = Files.walk(p)) { s.sorted(Comparator.reverseOrder()).forEach(x -> { try { Files.delete(x); } catch (IOException ignorado) { } }); }
        catch (IOException ignorado) { }
    }

    /** Desconecta e apaga a sessão (será preciso escanear o QR de novo). */
    public void sai(boolean limpaErro) {
        manualLogout = true;
        synchronized (trava) { if (tentativa != null) { tentativa.cancel(false); tentativa = null; } }
        LinkedWhatsAppClient c = cliente;
        status = "disconnected"; qrDataUrl = null; meId = null; meName = null; qrDesde = 0;
        if (limpaErro) lastError = null;
        grupos.clear();
        if (c != null && c.isConnected()) {
            try { WhatsApp.comPrazo(() -> { c.logout(); return null; }, 15); } catch (Exception ignorado) { }
        }
        fecha();
        String nome = nomeDesejado();
        apaga(dir);
        if (nome != null) grava("nome-perfil.txt", nome); // o nome escolhido vale para o próximo pareamento
    }

    /** Cliente conectado, ou erro "não conectado" (que a fila entende como "espere"). */
    public LinkedWhatsAppClient api() throws NaoConectado {
        LinkedWhatsAppClient c = api;
        if (c == null || !"connected".equals(status) || !c.isConnected()) {
            throw new NaoConectado(principal() ? WhatsApp.NAO_CONECTADO
                    : descartavel() ? "O número descartável não está conectado. Escaneie o QR code dele na tela Número descartável."
                    : "WhatsApp do número " + id + " não conectado. Escaneie o QR code dele em Canais.");
        }
        return c;
    }

    // ---------- nome do perfil ----------

    public void defineNome(String nome) throws Exception {
        grava("nome-perfil.txt", nome);
        if (api != null && "connected".equals(status)) aplicaNome(true);
    }

    void aplicaNome(boolean forca) {
        String nome = nomeDesejado();
        LinkedWhatsAppClient c = api;
        if (nome == null || c == null) return;
        if (forca || !nome.equals(meName)) {
            try { WhatsApp.comPrazo(() -> { c.editName(nome); return null; }, 30); }
            catch (Exception e) { throw new IllegalStateException(e.getMessage()); }
            meName = nome;
            log("Nome do perfil agora é \"" + nome + "\".");
        }
        // O servidor só põe o nome nas mensagens depois que o aparelho manda a presença com esse nome.
        try { WhatsApp.comPrazo(() -> { c.editPresence(ContactStatus.AVAILABLE); c.editPresence(ContactStatus.UNAVAILABLE); return null; }, 15); } catch (Exception ignorado) { }
    }

    void salvaGrupos() {
        grava("grupos.txt", String.join("\n", grupos));
    }

    boolean ehMeu(Jid j) {
        if (j == null) return false;
        String u = j.user();
        return u != null && (u.equals(meId) || u.equals(meLid));
    }

    /** Serviço do WhatsApp fora do ar. */
    public static class NaoConectado extends Exception {
        public NaoConectado(String m) { super(m); }
    }
}
