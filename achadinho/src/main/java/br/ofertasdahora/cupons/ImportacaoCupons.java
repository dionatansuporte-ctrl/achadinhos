package br.ofertasdahora.cupons;

import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Leitura de cupons a partir de texto colado e de canais públicos do Telegram (prévia web t.me/s/<canal>).
 * Canal "listão" (@melicupons): só a lista mais recente conta. Canal "alerta" (@AlertaCupons): um post por cupom,
 * misto de lojas; contam os da loja certa das últimas 24 h, valendo 24 h a partir do post.
 */
@Service
public class ImportacaoCupons {
    public static final long ALERTA_TTL_MS = 24 * 60 * 60_000L;
    private static final int LISTAO_MIN = 3;
    private static final Pattern CODE = Pattern.compile("^[A-Z][A-Z0-9]{3,}$|^[0-9][A-Z0-9]{3,}$");
    private static final Pattern STOP = Pattern.compile("https?://|cliquem|resgate|ajuda muito|ative aqui|#an[uú]ncio|^list[aã]o|^c[oó]digo:?$|^cupo(m|ns)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISCOUNT_START = Pattern.compile("^(R?\\$\\s*\\d|\\d+\\s*%|\\d+\\s*(off|reais)|-)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_LINE = Pattern.compile("^([A-Z0-9]+)(?:\\s*[-–:]\\s*(.*)|\\s+(.*))?$");
    private static final Pattern COLON = Pattern.compile("^(.*\\S)\\s*:\\s*([A-Z0-9]+(?:\\s+(?:ou\\s+)?[A-Z0-9]+)*)\\s*$");
    private static final Pattern EMOJI = Pattern.compile("[\\p{So}\\p{Cn}\\uFE0F\\u200D\\u20E3•*_~`]|[\\x{1F3FB}-\\x{1F3FF}]|[\\x{1F000}-\\x{1FFFF}]");

    private final Db db;

    public ImportacaoCupons(Db db) { this.db = db; }

    public static class Cupom {
        public String code, description, ref;
        public Double minPrice;
        public Instant validUntil;
    }

    private static boolean ehCodigo(String t) { return CODE.matcher(t).matches() && !t.matches("^(OFF|MAX|MIN|TOP|TUDO|SITE|LINK|FRETE|APP)$"); }

    private static Double dinheiro(String v) {
        if (v == null) return null;
        boolean dotDecimal = !v.contains(",") && v.matches("^\\d+\\.\\d{1,2}$");
        try {
            double n = Double.parseDouble(dotDecimal ? v : v.replace(".", "").replace(',', '.'));
            return Double.isFinite(n) && n > 0 ? n : null;
        } catch (NumberFormatException e) { return null; }
    }

    /** Compra mínima a partir da descrição ("acima de R$149", "em 1599", "R$200 off R$1299"). */
    public static Double compraMinima(String desc) {
        for (Pattern p : List.of(Pattern.compile("acima\\s+de\\s*R?\\$?\\s*([\\d.]+(?:,\\d{1,2})?)", Pattern.CASE_INSENSITIVE),
                Pattern.compile("\\bem\\s+(?:compras\\s+)?(?:de\\s+)?R?\\$?\\s*(\\d{2,}(?:[.,]\\d+)?)\\b", Pattern.CASE_INSENSITIVE),
                Pattern.compile("\\boff\\s+R?\\$?\\s*(\\d{2,}(?:[.,]\\d+)?)\\s*$", Pattern.CASE_INSENSITIVE))) {
            Matcher m = p.matcher(desc);
            if (m.find()) return dinheiro(m.group(1));
        }
        return null;
    }

    private static String normalizaDescricao(String desc) {
        Matcher m = Pattern.compile("^R?\\$?\\s*(\\d+(?:[.,]\\d+)?)\\s*off\\s+R?\\$?\\s*(\\d+(?:[.,]\\d+)?)$", Pattern.CASE_INSENSITIVE).matcher(desc);
        return m.find() ? "R$" + m.group(1) + " OFF acima de R$" + m.group(2) : desc;
    }

    private static String limpa(String t) { return EMOJI.matcher(t).replaceAll("").replaceAll("\\s+", " ").trim(); }

    /** Extrai os cupons de um texto livre. */
    public static Map<String, Object> leTexto(String text) {
        String[] raw = text.replace("\r", "").replaceAll("&#0?36;", "\\$").split("\n", -1);
        for (int i = 0; i < raw.length; i++) raw[i] = raw[i].trim();
        Matcher lm = Pattern.compile("https?://\\S+").matcher(text);
        String link = lm.find() ? lm.group() : null;
        Map<String, Cupom> out = new LinkedHashMap<>();
        for (int i = 0; i < raw.length; i++) {
            String line = raw[i];
            if (line.isEmpty() || STOP.matcher(limpa(line)).find()) continue;
            Matcher colon = COLON.matcher(line);
            if (colon.find()) {
                List<String> toks = Arrays.stream(colon.group(2).split("\\s+")).filter(t -> !t.equalsIgnoreCase("ou")).toList();
                List<String> codes = toks.stream().filter(ImportacaoCupons::ehCodigo).toList();
                if (!codes.isEmpty() && codes.size() == toks.size()) { for (String c : codes) adiciona(out, c, colon.group(1)); continue; }
            }
            String t = limpa(line);
            Matcher m = CODE_LINE.matcher(t);
            if (m.find() && ehCodigo(m.group(1))) {
                String inline = m.group(2) != null ? m.group(2) : (m.group(3) != null && DISCOUNT_START.matcher(m.group(3)).find() ? m.group(3) : null);
                if (m.group(3) != null && inline == null) continue; // "COLE O LINK...": não é cupom
                List<String> parts = new ArrayList<>();
                parts.add(inline == null ? "" : inline);
                int j = i + 1;
                if (inline == null) while (j < raw.length && raw[j].isEmpty()) j++;
                while (j < raw.length && !raw[j].isEmpty() && !STOP.matcher(limpa(raw[j])).find()) {
                    Matcher cm = CODE_LINE.matcher(limpa(raw[j]));
                    if (cm.find() && ehCodigo(cm.group(1))) break;
                    parts.add(raw[j]); j++;
                }
                adiciona(out, m.group(1), String.join(" ", parts.stream().filter(s -> !s.isEmpty()).toList()));
                i = j - 1;
            }
        }
        List<Map<String, Object>> coupons = new ArrayList<>();
        for (Cupom c : out.values()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("code", c.code); cm.put("description", c.description);
            if (c.minPrice != null) cm.put("minPrice", c.minPrice);
            coupons.add(cm);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("coupons", coupons);
        if (link != null) r.put("link", link);
        return r;
    }

    private static void adiciona(Map<String, Cupom> out, String code, String desc) {
        String description = normalizaDescricao(limpa(desc).replaceFirst("^[-–:]\\s*", "").replaceFirst("\\s*[-–:,]\\s*$", "")).replaceAll("\\bACIMA\\s+DE\\b", "acima de");
        if (out.containsKey(code)) return;
        Cupom c = new Cupom();
        c.code = code; c.description = description; c.minPrice = compraMinima(description);
        out.put(code, c);
    }

    private static String decodeHtml(String s) {
        return s.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("<[^>]+>", "")
                .replace("&amp;", "&").replaceAll("&#0?36;", "\\$").replace("&#33;", "!").replace("&#39;", "'")
                .replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").trim();
    }

    public record Post(String ref, String text, String at) {}

    /** "@canal", t.me/canal, t.me/s/canal, web.telegram.org/k/#@canal → "canal". */
    public static String nomeCanal(String channel) {
        return channel.trim().replaceFirst("(?i)^https?://", "").replaceFirst("(?i)^(web\\.)?t(elegram)?\\.me/(s/)?", "")
                .replaceFirst("(?i)^web\\.telegram\\.org/[a-z]/#", "").replaceFirst("^@", "").replaceFirst("[/?#].*$", "").trim();
    }

    public static List<String> listaCanais(String channels) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String c : channels.split("[,;\\n\\s]+")) { String n = nomeCanal(c); if (!n.isEmpty()) out.add(n); }
        return new ArrayList<>(out);
    }

    /** Mensagens da prévia pública de um canal (mais antigas primeiro). */
    public static List<Post> posts(String channel) {
        String name = nomeCanal(channel);
        if (!name.matches("[A-Za-z0-9_]{4,}")) throw new IllegalStateException("Canal do Telegram inválido. Use o nome público, ex.: melicupons.");
        Http.Resposta r = Http.get("https://t.me/s/" + name, Map.of("user-agent", "Mozilla/5.0", "accept", "text/html"));
        if (!r.ok()) throw new IllegalStateException("Telegram respondeu " + r.status() + " para o canal " + name + ".");
        List<Post> out = new ArrayList<>();
        Matcher m = Pattern.compile("data-post=\"([^\"]+)\"[\\s\\S]*?<div class=\"tgme_widget_message_text[^\"]*\"[^>]*>([\\s\\S]*?)</div>(?:[\\s\\S]*?<time datetime=\"([^\"]+)\")?").matcher(r.corpo());
        while (m.find()) out.add(new Post(m.group(1), decodeHtml(m.group(2)), m.group(3)));
        if (out.isEmpty()) throw new IllegalStateException("Não achei mensagens públicas em t.me/s/" + name + ". O canal é público?");
        return out;
    }

    /** De qual loja é o post (null = sem pista; OTHER = outra loja). */
    public static String lojaDoPost(String text) {
        if (Pattern.compile("shopee|shope\\b|s\\.shopee\\.com", Pattern.CASE_INSENSITIVE).matcher(text).find()) return "SHOPEE";
        if (Pattern.compile("amazon|amzn\\.to|\\ba\\.co/", Pattern.CASE_INSENSITIVE).matcher(text).find()) return "AMAZON";
        if (Pattern.compile("mercado\\s*livre|mercadolivre|mercadolibre|\\bmeli\\b|(?<!\\d\\s?)\\bml\\b", Pattern.CASE_INSENSITIVE).matcher(text).find()) return "MERCADO_LIVRE";
        if (Pattern.compile("magalu|magazine\\s*luiza|magazinevoce|americanas|aliexpress|casas\\s*bahia|kabum|netshoes|centauro|natura|boticario|ifood|temu|shein", Pattern.CASE_INSENSITIVE).matcher(text).find()) return "OTHER";
        return null;
    }

    private static long instante(String at) {
        if (at == null) return Long.MIN_VALUE;
        try { return OffsetDateTime.parse(at).toInstant().toEpochMilli(); } catch (Exception e) { return Long.MIN_VALUE; }
    }

    /** Cupons ativos de uma loja num canal, agora. */
    public static List<Cupom> ativosNoCanal(String channel, String marketplace) {
        List<Post> posts = posts(channel);
        String name = nomeCanal(channel);
        List<Cupom> out = new ArrayList<>();
        long listaEm = Long.MIN_VALUE;
        List<Cupom> ultimaLista = null;
        long agora = System.currentTimeMillis();
        for (Post post : posts) {
            String mkt = lojaDoPost(post.text);
            if (mkt != null && !mkt.equals(marketplace)) continue;
            List<Map<String, Object>> parsed = Texto.lista(leTexto(post.text).get("coupons")).stream().map(Texto::mapa).toList();
            if (parsed.isEmpty()) continue;
            long at = instante(post.at);
            String ref = post.ref.contains("/") ? post.ref : name + "/" + post.ref;
            if (parsed.size() >= LISTAO_MIN) {
                List<Cupom> list = new ArrayList<>();
                for (Map<String, Object> p : parsed) { Cupom c = new Cupom(); c.code = (String) p.get("code"); c.description = (String) p.get("description"); c.minPrice = Texto.numero(p.get("minPrice")); c.ref = ref; list.add(c); }
                if (ultimaLista == null || at >= listaEm) { ultimaLista = list; listaEm = at; }
                continue;
            }
            Instant validUntil = at != Long.MIN_VALUE ? Instant.ofEpochMilli(at + ALERTA_TTL_MS) : null;
            if (validUntil != null && validUntil.toEpochMilli() < agora) continue;
            for (Map<String, Object> p : parsed) { Cupom c = new Cupom(); c.code = (String) p.get("code"); c.description = (String) p.get("description"); c.minPrice = Texto.numero(p.get("minPrice")); c.ref = ref; c.validUntil = validUntil; out.add(c); }
        }
        List<Cupom> all = new ArrayList<>();
        if (ultimaLista != null) all.addAll(ultimaLista);
        all.addAll(out);
        return all;
    }

    /** Importa do(s) canal(is): os cupons TELEGRAM da loja passam a ser exatamente os ativos nos canais. */
    public Map<String, Object> importa(String userId, String marketplace, String channels) {
        List<String> names = listaCanais(channels);
        if (names.isEmpty()) throw new IllegalStateException("Informe o canal público do Telegram (ex.: melicupons).");
        List<Cupom> found = new ArrayList<>();
        List<String> errors = new ArrayList<>(), answered = new ArrayList<>();
        for (String name : names) {
            try { found.addAll(ativosNoCanal(name, marketplace)); answered.add(nomeCanal(name).toLowerCase()); }
            catch (RuntimeException e) { errors.add(name + ": " + e.getMessage()); }
        }
        if (errors.size() == names.size()) throw new IllegalStateException(String.join(" | ", errors));
        Map<String, Cupom> novos = new LinkedHashMap<>();
        for (Cupom c : found) {
            Cupom prev = novos.get(c.code);
            if (prev == null || (prev.validUntil != null && (c.validUntil == null || c.validUntil.isAfter(prev.validUntil)))) novos.put(c.code, c);
        }
        List<Map<String, Object>> current = db.lista("SELECT * FROM \"Coupon\" WHERE \"userId\" = :p0 AND marketplace = :p1 AND source = 'TELEGRAM'", userId, marketplace);
        Map<String, Map<String, Object>> byCode = new HashMap<>();
        for (Map<String, Object> c : current) byCode.put((String) c.get("code"), c);
        int added = 0, updated = 0;
        for (Cupom p : novos.values()) {
            Map<String, Object> c = byCode.get(p.code);
            if (c != null) {
                Double cm = Texto.numero(c.get("minPrice"));
                boolean same = Objects.equals(c.get("description"), p.description) && (cm == null ? 0 : cm) == (p.minPrice == null ? 0 : p.minPrice)
                        && Objects.equals(c.get("sourceRef"), p.ref) && Objects.equals(c.get("validUntil"), p.validUntil);
                if (!same) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("description", p.description); d.put("minPrice", p.minPrice); d.put("sourceRef", p.ref); d.put("validUntil", p.validUntil); d.put("updatedAt", Instant.now());
                    db.atualiza("Coupon", (String) c.get("id"), d);
                    updated++;
                }
            } else {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("userId", userId); d.put("marketplace", marketplace); d.put("code", p.code); d.put("description", p.description); d.put("minPrice", p.minPrice);
                d.put("source", "TELEGRAM"); d.put("sourceRef", p.ref); d.put("validUntil", p.validUntil); d.put("inProducts", false); d.put("enabled", true);
                d.put("createdAt", Instant.now()); d.put("updatedAt", Instant.now());
                db.insere("Coupon", d);
                added++;
            }
        }
        List<String> gone = new ArrayList<>();
        for (Map<String, Object> c : current) {
            if (novos.containsKey((String) c.get("code"))) continue;
            String ref = Texto.str(c.get("sourceRef"));
            if (ref == null || answered.contains(ref.split("/")[0].toLowerCase())) gone.add((String) c.get("id"));
        }
        if (!gone.isEmpty()) db.executa("DELETE FROM \"Coupon\" WHERE id IN (:p0)", gone);
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        for (Cupom c : novos.values()) refs.add(c.ref);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("post", String.join(", ", refs)); r.put("at", null); r.put("total", novos.size()); r.put("added", added); r.put("updated", updated); r.put("removed", gone.size()); r.put("errors", errors);
        return r;
    }
}
