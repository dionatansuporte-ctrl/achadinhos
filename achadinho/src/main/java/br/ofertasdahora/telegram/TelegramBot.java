package br.ofertasdahora.telegram;

import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import br.ofertasdahora.whatsapp.Midia;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ofertas nos canais e grupos do Telegram pelo Bot API oficial: o usuário cria o bot no @BotFather, cola o token,
 * põe o bot como administrador do canal (ou membro do grupo) e cadastra pelo @nome ou ID. Só o bot fala, e só onde foi colocado.
 */
@Service
public class TelegramBot {
    private static final Logger log = LoggerFactory.getLogger(TelegramBot.class);
    private static final int LEGENDA_MAX = 1024, TEXTO_MAX = 4096;
    private static final HttpClient CLIENTE = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private final Configuracoes cfg;
    private final Path arqChats = DotEnv.raiz().resolve("../apps/api/.cache/telegram-chats.json").normalize();
    private volatile Object[] botCache; // {instante, token, info}
    private Map<String, Object> estado; // {offset, chats}

    public TelegramBot(Configuracoes cfg) { this.cfg = cfg; }

    /** Serviço fora do ar (não conectou): a fila espera e tenta de novo. */
    public static class SemResposta extends Exception { public SemResposta(String m) { super(m); } }

    /** Pedido feito, mas a resposta não veio no prazo: a mensagem pode ter saído (não reenviar). */
    public static class SemConfirmacao extends Exception { public SemConfirmacao(String m) { super(m); } }

    private String token() {
        String t = cfg.get("TELEGRAM_BOT_TOKEN");
        t = t == null ? "" : t.trim();
        if (!t.matches("^\\d+:[A-Za-z0-9_-]{30,}$")) throw new IllegalStateException("Token do bot do Telegram não configurado. Cole o token do @BotFather na tela Telegram.");
        return t;
    }

    public boolean configurado() { return cfg.get("TELEGRAM_BOT_TOKEN") != null; }

    /** Erros do Telegram em português (os mais comuns). */
    static String amigavel(String d) {
        if (d == null) d = "";
        if (d.matches("(?is).*chat not found.*")) return "Canal ou contato não encontrado. Confira o @nome (ou o ID). Canal: o bot precisa ter sido adicionado nele. Contato: a pessoa precisa abrir o bot no Telegram e tocar em \"Iniciar\" primeiro.";
        if (d.matches("(?is).*(bot is not a member|not enough rights|have no rights|CHAT_WRITE_FORBIDDEN|need administrator rights).*")) return "O bot não tem permissão para publicar aí. Coloque o bot como administrador do canal (com \"Publicar mensagens\").";
        if (d.matches("(?is).*bot was blocked.*")) return "O contato bloqueou o bot no Telegram. Peça para ele desbloquear e tocar em \"Iniciar\" de novo.";
        if (d.matches("(?is).*bot can.?t initiate conversation.*|.*bot can not initiate.*")) return "O bot só fala com quem abriu a conversa primeiro. Peça ao contato para abrir o bot e tocar em \"Iniciar\".";
        if (d.matches("(?is).*(bot was kicked|user is deactivated).*")) return "O bot foi removido desse canal ou grupo (ou a conta do contato foi desativada). Adicione-o de novo.";
        if (d.matches("(?is).*Unauthorized.*")) return "Token do bot inválido ou revogado. Gere um novo no @BotFather e salve na tela Telegram.";
        if (d.matches("(?is).*(wrong file identifier|failed to get HTTP URL content|IMAGE_PROCESS_FAILED|PHOTO_INVALID_DIMENSIONS|wrong type of the web page content).*")) return "PHOTO:" + d;
        if (d.matches("(?is).*(Too Many Requests|retry after).*")) return "O Telegram pediu para esperar um pouco (limite de envios). A fila tenta de novo.";
        if (d.matches("(?is).*(message is too long|caption is too long).*")) return "Mensagem longa demais para o Telegram.";
        return d.isEmpty() ? "O Telegram não aceitou o pedido." : d;
    }

    @SuppressWarnings("unchecked")
    private Object chama(String metodo, Map<String, Object> corpo) throws SemResposta, SemConfirmacao {
        String t = token();
        Http.Resposta r;
        try { r = Http.postJson("https://api.telegram.org/bot" + t + "/" + metodo, corpo == null ? Map.of() : corpo, Map.of()); }
        catch (IllegalStateException e) {
            String m = String.valueOf(e.getMessage()).replace(t, "***"); // o token nunca vai para log nem tela
            // Tempo esgotado depois de mandar o pedido: o Telegram pode ter publicado. Não conectou: dá para tentar de novo.
            if (m.toLowerCase().contains("timed out") && metodo.startsWith("send")) throw new SemConfirmacao("O Telegram demorou a confirmar o envio; para não repetir a oferta, não tentei de novo.");
            throw new SemResposta("Telegram sem resposta (" + m + ").");
        }
        Map<String, Object> d = r.mapa();
        if (!r.ok() || !Boolean.TRUE.equals(d.get("ok"))) throw new IllegalStateException(amigavel(d.get("description") != null ? String.valueOf(d.get("description")) : "HTTP " + r.status()));
        return d.get("result");
    }

    private Object chamaSemFalha(String metodo, Map<String, Object> corpo) {
        try { return chama(metodo, corpo); } catch (SemResposta | SemConfirmacao e) { throw new IllegalStateException(e.getMessage()); }
    }

    /** "@canal", "t.me/canal", "canal" → "@canal"; "-1001234" fica como está. */
    public static String normalizaChat(String raw) {
        String s = (raw == null ? "" : raw).trim().replaceFirst("(?i)^https?://", "").replaceFirst("(?i)^(web\\.)?t(elegram)?\\.me/(s/)?", "").replaceFirst("[/?#].*$", "").trim();
        if (s.matches("^-?\\d{5,}$")) return s;
        String nome = s.replaceFirst("^@", "");
        if (!nome.matches("^[A-Za-z][A-Za-z0-9_]{3,31}$")) throw new IllegalArgumentException("Informe o @nome público do canal (ex.: @meucanal), o link t.me/... ou o ID numérico (ex.: -1001234567890).");
        return "@" + nome;
    }

    /** Dados do bot (getMe), em cache por 10 min. */
    public Map<String, Object> info() {
        String t = token();
        Object[] c = botCache;
        if (c != null && t.equals(c[1]) && System.currentTimeMillis() - (Long) c[0] < 10 * 60_000) return Texto.mapa(c[2]);
        Map<String, Object> me = Texto.mapa(chamaSemFalha("getMe", null));
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", me.get("id")); info.put("username", me.get("username")); info.put("name", me.get("first_name"));
        botCache = new Object[]{System.currentTimeMillis(), t, info};
        return info;
    }

    static String titulo(Map<String, Object> chat) {
        if (chat.get("title") != null) return String.valueOf(chat.get("title"));
        String n = String.join(" ", Arrays.asList(Texto.str(chat.get("first_name")), Texto.str(chat.get("last_name"))).stream().filter(Objects::nonNull).toList()).trim();
        if (!n.isEmpty()) return n;
        return chat.get("username") != null ? "@" + chat.get("username") : String.valueOf(chat.get("id"));
    }

    /** Dados do canal/grupo (ou contato) e se o bot pode publicar nele. */
    public Map<String, Object> chatInfo(String chatId) {
        Map<String, Object> chat = Texto.mapa(chamaSemFalha("getChat", Map.of("chat_id", chatId)));
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", chat.get("id")); info.put("type", chat.get("type")); info.put("title", titulo(chat)); info.put("username", chat.get("username"));
        if ("private".equals(chat.get("type"))) { info.put("role", "contato"); info.put("canPost", true); return info; }
        Map<String, Object> me = info();
        String role = "desconhecido";
        try { role = String.valueOf(Texto.mapa(chamaSemFalha("getChatMember", Map.of("chat_id", chat.get("id"), "user_id", me.get("id")))).getOrDefault("status", role)); } catch (RuntimeException ignorado) { }
        boolean pode = "channel".equals(chat.get("type")) ? List.of("administrator", "creator").contains(role) : !List.of("left", "kicked").contains(role);
        info.put("role", role); info.put("canPost", pode);
        try { info.put("members", chamaSemFalha("getChatMemberCount", Map.of("chat_id", chat.get("id")))); } catch (RuntimeException ignorado) { }
        return info;
    }

    // ---------- chats que o bot já viu (canal em que foi colocado, contato que tocou em Iniciar) ----------

    @SuppressWarnings("unchecked")
    private synchronized Map<String, Object> estado() {
        if (estado == null) {
            Map<String, Object> j = Map.of();
            try { if (Files.isRegularFile(arqChats)) j = Texto.mapa(Http.JSON.readValue(Files.readString(arqChats), Object.class)); } catch (Exception ignorado) { }
            estado = new LinkedHashMap<>();
            Double off = Texto.numero(j.get("offset"));
            estado.put("offset", off == null ? 0L : off.longValue());
            estado.put("chats", new LinkedHashMap<>(Texto.mapa(j.get("chats"))));
        }
        return estado;
    }

    private synchronized void salvaEstado() {
        try {
            Files.createDirectories(arqChats.getParent());
            Path tmp = arqChats.resolveSibling(arqChats.getFileName() + ".tmp");
            Files.writeString(tmp, Http.JSON.writeValueAsString(estado));
            Files.move(tmp, arqChats, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) { log.warn("[telegram] não salvou a lista de chats: {}", e.getMessage()); }
    }

    /** Lê as atualizações novas do bot e devolve os chats que apareceram agora (contato novo, canal novo). */
    @SuppressWarnings("unchecked")
    public synchronized List<Map<String, Object>> leAtualizacoes() {
        Map<String, Object> st = estado();
        Map<String, Object> chats = (Map<String, Object>) st.get("chats");
        Map<Object, Map<String, Object>> novos = new LinkedHashMap<>();
        for (int volta = 0; volta < 10; volta++) {
            long offset = ((Number) st.get("offset")).longValue();
            Map<String, Object> q = new LinkedHashMap<>();
            if (offset > 0) q.put("offset", offset);
            q.put("limit", 100); q.put("timeout", 0); q.put("allowed_updates", List.of("message", "channel_post", "my_chat_member"));
            List<Object> ups = Texto.lista(chamaSemFalha("getUpdates", q));
            if (ups.isEmpty()) break;
            for (Object o : ups) {
                Map<String, Object> u = Texto.mapa(o);
                st.put("offset", Math.max(((Number) st.get("offset")).longValue(), ((Number) u.get("update_id")).longValue() + 1));
                Map<String, Object> msg = Texto.mapa(u.get("message")), post = Texto.mapa(u.get("channel_post")), mcm = Texto.mapa(u.get("my_chat_member"));
                Map<String, Object> chat = !msg.isEmpty() ? Texto.mapa(msg.get("chat")) : !post.isEmpty() ? Texto.mapa(post.get("chat")) : Texto.mapa(mcm.get("chat"));
                if (chat.isEmpty()) continue;
                String key = String.valueOf(((Number) chat.get("id")).longValue());
                String status = Texto.str(Texto.mapa(mcm.get("new_chat_member")).get("status"));
                Map<String, Object> was = Texto.mapa(chats.get(key));
                Object date = msg.get("date") != null ? msg.get("date") : post.get("date") != null ? post.get("date") : mcm.get("date");
                Double dd = Texto.numero(date);
                Map<String, Object> seen = new LinkedHashMap<>();
                seen.put("id", ((Number) chat.get("id")).longValue()); seen.put("type", chat.get("type")); seen.put("title", titulo(chat)); seen.put("username", chat.get("username"));
                seen.put("seenAt", Instant.ofEpochSecond(dd == null ? Instant.now().getEpochSecond() : dd.longValue()).toString());
                // Bot bloqueado pelo contato ou expulso do grupo: fica marcado, para a tela não oferecer e o automático não insistir.
                if ("kicked".equals(status) || "left".equals(status)) { seen.put("blocked", true); chats.put(key, seen); novos.remove(seen.get("id")); continue; }
                chats.put(key, seen);
                if (was.isEmpty() || Boolean.TRUE.equals(was.get("blocked"))) novos.put(seen.get("id"), seen);
            }
            if (ups.size() < 100) break;
        }
        salvaEstado();
        return new ArrayList<>(novos.values());
    }

    /** Tudo que o bot já viu e ainda pode receber mensagem (mais recente primeiro). Contato tem type "private". */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> conhecidos() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : ((Map<String, Object>) estado().get("chats")).values()) { Map<String, Object> c = Texto.mapa(o); if (!Boolean.TRUE.equals(c.get("blocked"))) out.add(c); }
        out.sort((a, b) -> String.valueOf(b.getOrDefault("seenAt", "")).compareTo(String.valueOf(a.getOrDefault("seenAt", ""))));
        return out;
    }

    /** Link de convite do grupo/canal (o bot precisa ser admin com "Convidar usuários via link"). */
    public String linkConvite(String chatId, String username) {
        try {
            Map<String, Object> r = Texto.mapa(chamaSemFalha("createChatInviteLink", Map.of("chat_id", chatId, "name", "Robô de Ofertas 2.0")));
            if (r.get("invite_link") != null) return String.valueOf(r.get("invite_link"));
        } catch (RuntimeException e) {
            if (username != null && !username.isBlank()) return "https://t.me/" + username.replaceFirst("^@", "");
            throw new IllegalStateException("Não consegui criar o link de convite: " + e.getMessage() + " Coloque o bot como administrador do grupo com a permissão \"Convidar usuários via link\".");
        }
        if (username != null && !username.isBlank()) return "https://t.me/" + username.replaceFirst("^@", "");
        throw new IllegalStateException("O Telegram não devolveu o link de convite do grupo.");
    }

    // ---------- envio ----------

    /** Formatação do WhatsApp (*negrito*, ~riscado~, _itálico_) → HTML do Telegram, com o resto escapado. Links ficam intactos. */
    public static String html(String text) {
        StringBuilder out = new StringBuilder();
        String[] linhas = (text == null ? "" : text).split("\n", -1);
        Pattern link = Pattern.compile("(https?://[^\\s<>\"']+)", Pattern.CASE_INSENSITIVE);
        for (int i = 0; i < linhas.length; i++) {
            if (i > 0) out.append('\n');
            Matcher m = link.matcher(linhas[i]);
            int pos = 0;
            while (m.find()) {
                out.append(marca(esc(linhas[i].substring(pos, m.start()))));
                out.append(esc(m.group()));
                pos = m.end();
            }
            out.append(marca(esc(linhas[i].substring(pos))));
        }
        return out.toString();
    }

    private static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    private static String marca(String s) {
        return s.replaceAll("\\*([^*\\n]+)\\*", "<b>$1</b>").replaceAll("~([^~\\n]+)~", "<s>$1</s>").replaceAll("(^|[\\s(])_([^_\\n]+)_(?=[\\s).,!?:;]|$)", "$1<i>$2</i>");
    }

    /** Foto enviada como arquivo (quando o Telegram não consegue baixar a foto da loja). */
    private Map<String, Object> fotoPorArquivo(String chatId, String imageUrl, String legenda) throws Exception {
        Midia.Imagem img = Midia.baixa(imageUrl);
        if (img.bytes().length > 10 * 1024 * 1024) throw new IllegalStateException("Foto do produto acima de 10 MB; o Telegram não aceita.");
        String b = "----achadinho" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        java.util.function.BiConsumer<String, String> campo = (k, v) -> body.writeBytes(("--" + b + "\r\nContent-Disposition: form-data; name=\"" + k + "\"\r\n\r\n" + v + "\r\n").getBytes(StandardCharsets.UTF_8));
        campo.accept("chat_id", chatId);
        if (legenda != null) { campo.accept("caption", legenda); campo.accept("parse_mode", "HTML"); }
        body.writeBytes(("--" + b + "\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"oferta." + (img.mime().contains("png") ? "png" : "jpg") + "\"\r\nContent-Type: " + img.mime() + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(img.bytes());
        body.writeBytes(("\r\n--" + b + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> r = CLIENTE.send(HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot" + token() + "/sendPhoto")).timeout(Duration.ofSeconds(60))
                .header("content-type", "multipart/form-data; boundary=" + b).POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        Map<String, Object> d = Texto.mapa(Http.JSON.readValue(r.body(), Object.class));
        if (!Boolean.TRUE.equals(d.get("ok"))) throw new IllegalStateException(amigavel(Texto.str(d.get("description"))));
        return Texto.mapa(d.get("result"));
    }

    /** Oferta: foto do produto com o texto na legenda (texto longo vai separado). Devolve {messageId, chatId, photo}. */
    public Map<String, Object> enviaOferta(String chatId, String texto, String imageUrl) throws SemResposta, SemConfirmacao {
        // Corta o texto ANTES de virar HTML: cortar depois podia partir uma tag e o Telegram recusava ("can't parse entities").
        String h = html(Texto.corta(texto == null ? "" : texto, 3800));
        Map<String, Object> enviado = null;
        if (imageUrl != null && !imageUrl.isBlank()) {
            String legenda = h.length() <= LEGENDA_MAX ? h : null;
            Map<String, Object> q = new LinkedHashMap<>(Map.of("chat_id", chatId, "photo", imageUrl));
            if (legenda != null) { q.put("caption", legenda); q.put("parse_mode", "HTML"); }
            // Imagem de cupom (feita aqui, o Telegram não tem de onde baixar): vai direto como arquivo.
            if (br.ofertasdahora.cupons.CupomImagem.eh(imageUrl)) {
                try { enviado = fotoPorArquivo(chatId, imageUrl, legenda); } catch (Exception x) { enviado = null; }
            } else try { enviado = Texto.mapa(chama("sendPhoto", q)); }
            catch (IllegalStateException e) {
                if (!String.valueOf(e.getMessage()).startsWith("PHOTO:")) throw e;
                try { enviado = fotoPorArquivo(chatId, imageUrl, legenda); } catch (Exception x) { enviado = null; } // sem foto não perde a oferta
            }
            if (enviado != null && legenda != null) return resultado(enviado, true);
            Map<String, Object> m = new LinkedHashMap<>(Map.of("chat_id", chatId, "text", h, "parse_mode", "HTML", "link_preview_options", Map.of("is_disabled", enviado != null)));
            if (enviado == null) return resultado(Texto.mapa(chama("sendMessage", m)), false);
            // A foto já saiu: se o texto falhar agora, NÃO lança erro (a fila tentaria de novo e mandaria a foto outra vez).
            try { return resultado(Texto.mapa(chama("sendMessage", m)), true); }
            catch (Exception e) { log.warn("[telegram] a foto saiu em {}, mas o texto não: {}", chatId, e.getMessage()); return resultado(enviado, true); }
        }
        return resultado(Texto.mapa(chama("sendMessage", Map.of("chat_id", chatId, "text", h, "parse_mode", "HTML"))), false);
    }

    private static Map<String, Object> resultado(Map<String, Object> msg, boolean foto) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("messageId", msg.get("message_id")); r.put("chatId", Texto.mapa(msg.get("chat")).get("id")); r.put("photo", foto);
        return r;
    }

    /** Link público da mensagem: canal com @nome → t.me/nome/ID; privado (-100...) → t.me/c/<id>/ID. */
    public static String linkDoPost(String destino, Map<String, Object> tg) {
        Object id = tg == null ? null : tg.get("messageId");
        if (id == null) return null;
        if (destino.startsWith("@")) return "https://t.me/" + destino.substring(1) + "/" + id;
        String chat = tg.get("chatId") != null ? String.valueOf(tg.get("chatId")) : destino;
        Matcher m = Pattern.compile("^-100(\\d+)$").matcher(chat.replaceAll("\\.0$", ""));
        return m.find() ? "https://t.me/c/" + m.group(1) + "/" + String.valueOf(id).replaceAll("\\.0$", "") : null;
    }
}
