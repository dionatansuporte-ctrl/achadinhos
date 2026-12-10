package br.ofertasdahora.lojas;

import br.ofertasdahora.config.Configuracoes;
import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.util.Hex;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mercado Livre: sessão de afiliado por cookies e link oficial do gerador do portal de afiliados.
 *
 * O usuário cola em Configurações os cookies da conta logada (ML_COOKIES, criptografado como as outras
 * credenciais) e a etiqueta de afiliado (ML_AFFILIATE_TAG). Com a sessão válida, o link de cada produto sai do
 * mesmo gerador que o portal usa (link curto oficial, com a etiqueta). Sem sessão, com sessão vencida ou se o
 * gerador falhar, quem chama continua com o link antigo (URL + ML_AFFILIATE_SUFFIX): nenhum envio para por isso.
 *
 * Os cookies só são enviados para www.mercadolivre.com.br, sem seguir redirecionamento (um redirecionamento
 * para a tela de login é justamente o sinal de sessão vencida).
 */
@Service
public class MlAfiliado {
    private static final Logger log = LoggerFactory.getLogger(MlAfiliado.class);
    private static final String GERADOR_PADRAO = "https://www.mercadolivre.com.br/affiliate-program/api/v2/affiliates/createLink";
    private static final String PAGINA = "https://www.mercadolivre.com.br/afiliados/linkbuilder";
    // Produto de catálogo: o gerador só aceita produto (ITEM, PRODUCT ou USER_PRODUCT), não página de lista.
    private static final String URL_TESTE = "https://www.mercadolivre.com.br/p/MLB50997439";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final long PAUSA_ERRO_MS = 10 * 60_000L;
    private static final int MAX_CACHE = 5000;
    private static final int LOTE = 20;

    private enum Estado { DESCONHECIDA, VALIDA, VENCIDA, ERRO }

    private static final class Falha extends RuntimeException {
        final Estado estado;
        Falha(Estado estado, String msg) { super(msg); this.estado = estado; }
    }

    private final Configuracoes cfg;
    private final Object chamada = new Object();
    private volatile Estado estado = Estado.DESCONHECIDA;
    private volatile String mensagem = "";
    private volatile Instant conferidoEm;
    private volatile String ultimoLink;
    // Motivo que o gerador deu para não criar o link (ex.: "The type must be ITEM..."), para o teste mostrar.
    private volatile String ultimaRecusa;
    // Sessão em uso: muda quando o usuário salva outros cookies ou outra etiqueta.
    private volatile String digital = "";
    private String cookiesSessao = "";
    private String csrf;
    // Link já gerado por etiqueta + URL: o gerador não é chamado de novo a cada busca ou envio.
    private final LinkedHashMap<String, String> cache = new LinkedHashMap<>(256, 0.75f, true);
    private boolean cacheLido = false;

    /** Aviso no WhatsApp quando os links trocam para o reserva e quando voltam (pedido do usuário em 2026-12-10). */
    private final org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.envio.AvisoZap> aviso;

    public MlAfiliado(Configuracoes cfg, org.springframework.beans.factory.ObjectProvider<br.ofertasdahora.envio.AvisoZap> aviso) { this.cfg = cfg; this.aviso = aviso; }

    // ---------- Cadastro ----------

    /**
     * Aceita os cookies do jeito que o usuário conseguir copiar: "nome=valor; nome2=valor2", com "Cookie:" na
     * frente, o JSON das extensões de exportar cookies ([{name, value}, ...]) ou um "Copiar como cURL" inteiro.
     * Devolve "nome=valor; ..." ou "" se não houver cookie reconhecível.
     */
    public static String normalizaCookies(String raw) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty() || ehLink(s)) return "";
        // "Copiar como cURL (cmd)" do Chrome no Windows: aspas viram ^" e todo caractere especial vem com ^ na frente.
        if (s.contains("^\"")) s = s.replaceAll("\\^(.)", "$1");
        LinkedHashMap<String, String> c = new LinkedHashMap<>();
        // "Copiar como PowerShell": $session.Cookies.Add((New-Object System.Net.Cookie("nome", "valor", "/", ".mercadolivre.com.br")))
        Matcher ps = Pattern.compile("System\\.Net\\.Cookie\\(\\s*\"([^\"]+)\"\\s*,\\s*\"([^\"]*)\"").matcher(s);
        while (ps.find()) c.put(ps.group(1).strip(), ps.group(2).strip());
        // Formato Netscape (cookies.txt, "Export → Netscape" do Cookie-Editor): domínio TAB flag TAB caminho TAB seguro TAB validade TAB nome TAB valor.
        if (c.isEmpty() && s.contains("\t")) {
            for (String linha : s.split("\\r?\\n")) {
                String l = linha.strip();
                if (l.startsWith("#HttpOnly_")) l = l.substring(10);
                else if (l.isEmpty() || l.startsWith("#")) continue;
                String[] f = l.split("\t");
                if (f.length >= 7) c.put(f[5].strip(), f[6].strip());
            }
        }
        if (s.startsWith("[") || s.startsWith("{")) {
            try {
                Object j = Http.JSON.readValue(s, Object.class);
                // Qualquer exportador: procura objetos {name, value} em qualquer nível (lista solta, {"cookies": [...]}, por domínio...).
                coletaJson(j, c, 0);
                // Só um mapa simples {"nome": "valor", ...} sem nada aninhado vale como lista de cookies.
                if (c.isEmpty() && j instanceof Map<?, ?> m && m.values().stream().allMatch(v -> v instanceof String))
                    m.forEach((k, v) -> c.put(String.valueOf(k).strip(), ((String) v).strip()));
            } catch (Exception ignorado) { /* não era JSON: tenta como texto */ }
        }
        if (c.isEmpty()) {
            String texto = s;
            Matcher h = Pattern.compile("(?is)(?:-H|--header)\\s+(['\"])cookie:\\s*(.*?)\\1").matcher(s);
            Matcher b = Pattern.compile("(?is)(?:-b|--cookie)\\s+(['\"])(.*?)\\1").matcher(s);
            if (h.find()) texto = h.group(2);
            else if (b.find()) texto = b.group(2);
            // Comando inteiro sem a parte dos cookies: não sai cookie nenhum (antes virava um "cookie" de lixo).
            else if (s.regionMatches(true, 0, "curl", 0, 4) || s.contains("Invoke-WebRequest")) texto = "";
            texto = texto.replaceFirst("(?i)^cookie:\\s*", "");
            for (String p : texto.split(";")) {
                int i = p.indexOf('=');
                if (i > 0) c.put(p.substring(0, i).strip(), p.substring(i + 1).strip());
            }
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : c.entrySet()) {
            // Só nome e valor que cabem num cabeçalho Cookie (nada de quebra de linha, espaço ou ponto e vírgula).
            if (!e.getKey().matches("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+") || !e.getValue().matches("[\\x21-\\x3A\\x3C-\\x7E]*")) continue;
            if (out.length() > 0) out.append("; ");
            out.append(e.getKey()).append('=').append(e.getValue());
        }
        return out.toString();
    }

    private static void coletaJson(Object o, Map<String, String> c, int nivel) {
        if (nivel > 6) return;
        if (o instanceof List<?> l) { for (Object x : l) coletaJson(x, c, nivel + 1); return; }
        if (!(o instanceof Map<?, ?> mapa)) return;
        Object n = mapa.get("name"), v = mapa.get("value");
        if (n instanceof String nome && v != null && !(v instanceof Map) && !(v instanceof List)) {
            Object dom = mapa.get("domain");
            // Cookie de outro site exportado junto: não vai para o Mercado Livre.
            if (dom == null || String.valueOf(dom).toLowerCase(Locale.ROOT).matches(".*mercadoli[vb]re\\.com.*|.*meli\\.la.*")) c.put(nome.strip(), String.valueOf(v).strip());
            return;
        }
        for (Object x : mapa.values()) coletaJson(x, c, nivel + 1);
    }

    /** Um link colado no lugar dos cookies (ex.: o link /social/ ou do gerador): vai no "ID de afiliado". */
    public static boolean ehLink(String raw) {
        return raw != null && raw.strip().matches("(?is)^https?://\\S+$");
    }

    /** Conta logada no ML manda dezenas de cookies; poucos quer dizer que veio só um pedaço ou de outro site. */
    public static final int MIN_COOKIES = 5;

    public static int contaCookies(String normalizado) {
        return normalizado == null || normalizado.isBlank() ? 0 : normalizado.split("; ").length;
    }

    private String cookies() {
        String c = cfg.get("ML_COOKIES");
        return c == null ? "" : normalizaCookies(c);
    }

    /** Etiqueta do campo próprio; em branco, o matt_word do "ID de afiliado nos links" (é a mesma etiqueta). */
    public String etiqueta() {
        String t = cfg.get("ML_AFFILIATE_TAG");
        if (t != null && !t.isBlank()) return t.strip();
        String sufixo = MercadoLivre.normalizaSufixo(cfg.get("ML_AFFILIATE_SUFFIX"));
        for (String p : sufixo.split("&")) {
            String[] kv = p.split("=", 2);
            if (kv.length == 2 && kv[0].equals("matt_word") && !kv[1].isBlank()) return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
        }
        return "";
    }

    public boolean cadastrada() { return !cookies().isEmpty() && !etiqueta().isEmpty(); }

    // ---------- Links ----------

    private static String host(String url) {
        try {
            URI u = URI.create(url.strip());
            return "https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null ? u.getHost().toLowerCase(Locale.ROOT) : null;
        } catch (Exception e) { return null; }
    }

    /** Endereço https do próprio Mercado Livre (página de produto, lista, link curto...). */
    public static boolean ehMercadoLivre(String url) {
        if (url == null) return false;
        String h = host(url);
        if (h == null) return false;
        for (String d : List.of("mercadolivre.com.br", "mercadolivre.com", "mercadolibre.com", "meli.la"))
            if (h.equals(d) || h.endsWith("." + d)) return true;
        return false;
    }

    /** Link que já é de afiliado: curto oficial (meli.la, /sec/) ou com os parâmetros de rastreio. */
    public static boolean ehLinkDeAfiliado(String url) {
        if (!ehMercadoLivre(url)) return false;
        try {
            URI u = URI.create(url.strip());
            String q = u.getRawQuery() == null ? "" : u.getRawQuery();
            return "meli.la".equals(host(url)) || (u.getPath() != null && u.getPath().startsWith("/sec/")) || q.contains("matt_tool=") || q.contains("matt_word=");
        } catch (Exception e) { return false; }
    }

    private static boolean curtoOficial(String url) {
        if (!ehMercadoLivre(url)) return false;
        try {
            URI u = URI.create(url.strip());
            return "meli.la".equals(host(url)) || (u.getPath() != null && u.getPath().startsWith("/sec/"));
        } catch (Exception e) { return false; }
    }

    /**
     * Links oficiais para as URLs (as que derem certo). Nunca lança erro: o que faltar no retorno fica por conta
     * do link antigo, com sufixo. Usa o que já foi gerado antes e só chama o gerador para o que é novo.
     */
    public Map<String, String> links(Collection<String> urls) { return links(urls, false); }

    /** Link oficial de uma URL, ou null se não deu (sem sessão, vencida, gerador fora). */
    public String link(String url) { return url == null ? null : links(List.of(url)).get(url); }

    /**
     * O melhor link para gravar no produto: o que o usuário já trouxe se for curto oficial; senão o gerado
     * agora; senão o que veio (link com sufixo).
     */
    public String preferido(String urlProduto, String reserva) {
        if (reserva != null && curtoOficial(reserva)) return reserva;
        String l = link(urlProduto);
        return l != null ? l : reserva;
    }

    private Map<String, String> links(Collection<String> urls, boolean forca) {
        Map<String, String> out = new LinkedHashMap<>();
        String cookies, tag;
        try { cookies = cookies(); tag = etiqueta(); } catch (RuntimeException e) { return out; }
        if (cookies.isEmpty() || tag.isEmpty()) return out;
        List<String> faltam = new ArrayList<>();
        for (String u : new LinkedHashSet<>(urls)) {
            if (u == null || !ehMercadoLivre(u)) continue;
            String pronto = forca ? null : doCache(tag, u);
            if (pronto != null) out.put(u, pronto); else faltam.add(u);
        }
        if (faltam.isEmpty()) return out;
        synchronized (chamada) {
            acerta(cookies, tag);
            if (!forca && pausada()) return out;
            try {
                Map<String, String> novos = new LinkedHashMap<>();
                for (int i = 0; i < faltam.size(); i += LOTE) novos.putAll(gera(faltam.subList(i, Math.min(faltam.size(), i + LOTE)), tag));
                if (!novos.isEmpty()) {
                    guarda(tag, novos);
                    out.putAll(novos);
                    ultimoLink = novos.values().iterator().next();
                    marca(Estado.VALIDA, "Sessão válida: os links saem do gerador oficial, com a etiqueta " + tag + ".");
                } else if (forca) {
                    // Resposta 200 do gerador só vem com a conta logada: a sessão vale, só este produto não gerou link.
                    marca(Estado.VALIDA, "Sessão válida (conta logada), mas o produto de teste não gerou link" + (ultimaRecusa == null ? "" : ": " + ultimaRecusa)
                            + ". Se for erro de etiqueta, confira se \"" + tag + "\" é a etiqueta do portal de afiliados.");
                }
            } catch (Falha f) {
                marca(f.estado, f.getMessage());
            } catch (RuntimeException e) {
                marca(Estado.ERRO, "Não consegui falar com o gerador de links do Mercado Livre: " + e.getMessage());
            }
        }
        return out;
    }

    private void acerta(String cookies, String tag) {
        String d = Hex.sha256(cookies + "|" + tag);
        if (d.equals(digital)) return;
        digital = d; cookiesSessao = cookies; csrf = null;
        estado = Estado.DESCONHECIDA; mensagem = ""; conferidoEm = null;
    }

    /** Vencida: só volta com cookies novos ou pelo "Testar conexão". Erro: espera 10 min antes de tentar de novo. */
    private boolean pausada() {
        if (estado == Estado.VENCIDA) return true;
        return estado == Estado.ERRO && conferidoEm != null && conferidoEm.plusMillis(PAUSA_ERRO_MS).isAfter(Instant.now());
    }

    private void marca(Estado novo, String msg) {
        if (novo != estado) {
            if (novo == Estado.VALIDA) log.info("[ml-afiliado] sessão válida");
            else log.warn("[ml-afiliado] {}: {}", novo, msg);
            avisaTroca(estado, novo, msg);
        }
        estado = novo; mensagem = msg; conferidoEm = Instant.now();
    }

    /**
     * Sessão vencida ou gerador fora: os links do Mercado Livre passam a sair com o link reserva (URL + sufixo).
     * Avisa na troca e na volta; o mesmo problema não repete o aviso em 6 h (o reinício do sistema zera o estado).
     */
    private void avisaTroca(Estado antes, Estado novo, String msg) {
        try {
            br.ofertasdahora.envio.AvisoZap z = aviso.getIfAvailable();
            if (z == null) return;
            boolean ruim = novo == Estado.VENCIDA || novo == Estado.ERRO;
            boolean eraRuim = antes == Estado.VENCIDA || antes == Estado.ERRO;
            if (ruim && !eraRuim) {
                z.unico("ml-link-" + novo, java.time.Duration.ofHours(6), "🔗 *Mercado Livre: troca de link*\n\nOs links do Mercado Livre deixaram de sair pelo gerador oficial e estão indo com o link reserva (com a etiqueta no fim do endereço).\n\n_Motivo: " + Texto.corta(msg, 220) + "_\n\n"
                        + (novo == Estado.VENCIDA ? "Para voltar ao link oficial, cole os cookies novos em Configurações → Mercado Livre e clique em Testar conexão." : "Vou tentar de novo sozinho em 10 minutos. Se continuar, confira os cookies em Configurações → Mercado Livre.") + " 😉");
            } else if (novo == Estado.VALIDA && eraRuim) {
                z.esquece("ml-link-VENCIDA"); z.esquece("ml-link-ERRO");
                z.mensagem("✅ *Mercado Livre: link oficial voltou*\n\nOs links do Mercado Livre voltaram a sair pelo gerador oficial. Tudo certo! 😉");
            }
        } catch (RuntimeException e) { log.warn("[ml-afiliado] aviso de troca de link: {}", e.getMessage()); }
    }

    // ---------- Gerador ----------

    private static String gerador() {
        String u = DotEnv.get("ML_LINKBUILDER_URL");
        // Os cookies só podem ir para o próprio Mercado Livre.
        return u != null && ehMercadoLivre(u) && !"meli.la".equals(host(u)) ? u.strip() : GERADOR_PADRAO;
    }

    private Map<String, String> cabecalhos(boolean json) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("cookie", cookiesSessao);
        h.put("user-agent", UA);
        h.put("accept-language", "pt-BR,pt;q=0.9");
        if (json) {
            h.put("accept", "application/json, text/plain, */*");
            h.put("origin", "https://www.mercadolivre.com.br");
            h.put("referer", PAGINA);
            h.put("x-requested-with", "XMLHttpRequest");
            if (csrf != null) h.put("x-csrf-token", csrf);
        } else {
            h.put("accept", "text/html,application/xhtml+xml");
        }
        return h;
    }

    private static boolean foiParaLogin(Http.Resposta r) {
        if (r.status() < 300 || r.status() >= 400) return false;
        String l = r.cabecalho("location");
        return l == null || l.contains("/login") || l.contains("/lgz/") || l.contains("registration");
    }

    private static final String VENCIDA_MSG = "A sessão do Mercado Livre venceu ou os cookies não são de uma conta logada. Entre de novo no Mercado Livre pelo navegador, copie os cookies e cole aqui.";

    private Map<String, String> gera(List<String> urls, String tag) {
        Map<String, Object> corpo = new LinkedHashMap<>();
        corpo.put("urls", urls);
        corpo.put("tag", tag);
        Http.Resposta r = Http.postJsonSemRedirect(gerador(), corpo, cabecalhos(true));
        boolean pedeCsrf = r.status() == 403 || (r.corpo() != null && r.corpo().toLowerCase(Locale.ROOT).contains("csrf"));
        if (pedeCsrf && !foiParaLogin(r)) {
            // O portal confere um código da própria página do gerador: busca e tenta mais uma vez.
            carregaPagina();
            r = Http.postJsonSemRedirect(gerador(), corpo, cabecalhos(true));
        }
        if (r.status() == 401 || foiParaLogin(r)) throw new Falha(Estado.VENCIDA, VENCIDA_MSG);
        if (r.status() == 403) throw new Falha(Estado.ERRO, "O Mercado Livre recusou o pedido do link (403). Pode ser a proteção contra robôs ou a conta ainda não estar no programa de afiliados. Os envios seguem com o link antigo.");
        if (r.status() == 429) throw new Falha(Estado.ERRO, "O Mercado Livre limitou as chamadas por enquanto (429). Os envios seguem com o link antigo e tento de novo em 10 minutos.");
        if (!r.ok()) throw new Falha(Estado.ERRO, "O gerador de links do Mercado Livre respondeu " + r.status() + ". Os envios seguem com o link antigo.");
        Object json = r.json();
        if (json == null) throw new Falha(Estado.ERRO, "O gerador de links do Mercado Livre respondeu algo que não entendi. Os envios seguem com o link antigo.");
        Map<String, String> achados = extrai(json, urls);
        ultimaRecusa = achados.size() < urls.size() ? recusa(json) : null;
        return achados;
    }

    /** Primeira mensagem de erro que o gerador devolveu para algum produto. */
    private static String recusa(Object json) {
        if (json instanceof Map<?, ?> m && m.get("urls") instanceof List<?> l)
            for (Object o : l) if (o instanceof Map<?, ?> item && item.get("error_code") != null && item.get("message") != null) return String.valueOf(item.get("message"));
        return null;
    }

    /** Abre a página do gerador com a sessão: confirma o login, atualiza cookies e pega o código anti-CSRF. */
    private void carregaPagina() {
        Http.Resposta p = Http.getSemRedirect(PAGINA, cabecalhos(false));
        if (p.status() == 401 || foiParaLogin(p)) throw new Falha(Estado.VENCIDA, VENCIDA_MSG);
        List<String> novos = p.cabecalhos().get("set-cookie");
        if (novos != null && !novos.isEmpty()) {
            StringBuilder junto = new StringBuilder(cookiesSessao);
            for (String sc : novos) junto.append("; ").append(sc.split(";", 2)[0]);
            cookiesSessao = normalizaCookies(junto.toString()); // mesmo nome: vale o último
        }
        String html = p.corpo() == null ? "" : p.corpo();
        for (String re : List.of("name=\"csrf-token\"\\s+content=\"([^\"]+)\"", "content=\"([^\"]+)\"\\s+name=\"csrf-token\"",
                "\"csrf_?[tT]oken\"\\s*:\\s*\"([^\"]+)\"", "name=\"_csrf\"\\s+value=\"([^\"]+)\"")) {
            Matcher m = Pattern.compile(re).matcher(html);
            if (m.find()) { csrf = m.group(1); return; }
        }
    }

    /** Acha na resposta os links de afiliado, na ordem das URLs pedidas (o formato exato do portal pode mudar). */
    static Map<String, String> extrai(Object json, List<String> urls) {
        List<String[]> achados = new ArrayList<>(); // [link, origem]
        coleta(json, achados, 0);
        Map<String, String> out = new LinkedHashMap<>();
        if (achados.size() == urls.size()) {
            for (int i = 0; i < urls.size(); i++) out.put(urls.get(i), achados.get(i)[0]);
            return out;
        }
        for (String[] a : achados) if (a[1] != null && urls.contains(a[1])) out.putIfAbsent(a[1], a[0]);
        return out;
    }

    private static void coleta(Object o, List<String[]> achados, int nivel) {
        if (nivel > 6) return;
        if (o instanceof List<?> l) { for (Object x : l) coleta(x, achados, nivel + 1); return; }
        if (!(o instanceof Map<?, ?>)) return;
        Map<String, Object> m = Texto.mapa(o);
        String link = null;
        for (String k : List.of("short_url", "shortUrl", "short_link", "shortLink", "short", "affiliate_url", "affiliateUrl", "long_url", "longUrl", "link")) {
            String v = Texto.str(m.get(k));
            if (v != null && ehLinkDeAfiliado(v)) { link = v.strip(); break; }
        }
        if (link != null) {
            String origem = null;
            for (String k : List.of("origin_url", "originUrl", "original_url", "originalUrl", "url")) {
                String v = Texto.str(m.get(k));
                if (v != null && !v.isBlank()) { origem = v.strip(); break; }
            }
            achados.add(new String[]{link, origem});
            return;
        }
        for (Object v : m.values()) coleta(v, achados, nivel + 1);
    }

    // ---------- Vitrine do portal de afiliados ----------

    private static final String VITRINE = "https://www.mercadolivre.com.br/afiliados/hub";
    private static final long VITRINE_VALE_MS = 20 * 60_000L;
    private static final long VITRINE_PAUSA_MS = 6 * 60 * 60_000L;
    private final Object vitrineTrava = new Object();
    private List<Oferta> vitrineLista = List.of();
    private long vitrineEm = 0, vitrinePausaAte = 0;

    /**
     * Ofertas recomendadas da página inicial do portal de afiliados (a mesma que o afiliado vê logado): título, foto,
     * preço, preço anterior, desconto, comissão e vendidos. É a fonte de preço quando a API do Mercado Livre nega a
     * busca (pedido do usuário em 2026-12-08). Só essa página, uma leitura a cada 20 min no máximo; se o Mercado
     * Livre pedir verificação (captcha), não insiste: para por 6 h. Nunca lança erro: sem sessão ou sem oferta, lista vazia.
     */
    public List<Oferta> vitrine() {
        String cookies, tag;
        try { cookies = cookies(); tag = etiqueta(); } catch (RuntimeException e) { return List.of(); }
        if (cookies.isEmpty() || tag.isEmpty()) return List.of();
        synchronized (vitrineTrava) {
            long agora = System.currentTimeMillis();
            if (agora - vitrineEm < VITRINE_VALE_MS) return copias(vitrineLista);
            if (agora < vitrinePausaAte) return List.of();
            vitrineEm = agora;
            try {
                Http.Resposta r;
                synchronized (chamada) {
                    acerta(cookies, tag);
                    if (estado == Estado.VENCIDA) return List.of();
                    r = Http.getSemRedirect(VITRINE, cabecalhos(false));
                    if (r.status() == 401 || (foiParaLogin(r) && !pedeVerificacao(r))) { marca(Estado.VENCIDA, VENCIDA_MSG); vitrineLista = List.of(); return List.of(); }
                }
                if (pedeVerificacao(r)) {
                    vitrinePausaAte = agora + VITRINE_PAUSA_MS;
                    vitrineLista = List.of();
                    log.warn("[ml-afiliado] o Mercado Livre pediu verificação para abrir a vitrine de afiliados; não insisto, tento de novo em 6 h");
                    return List.of();
                }
                if (!r.ok()) { log.warn("[ml-afiliado] vitrine de afiliados respondeu {}", r.status()); vitrineLista = List.of(); return List.of(); }
                vitrineLista = leVitrine(r.corpo());
                log.info("[ml-afiliado] vitrine de afiliados: {} oferta(s) com preço", vitrineLista.size());
            } catch (RuntimeException e) {
                log.warn("[ml-afiliado] não consegui ler a vitrine de afiliados: {}", e.getMessage());
                vitrineLista = List.of();
            }
            return copias(vitrineLista);
        }
    }

    private static List<Oferta> copias(List<Oferta> l) { return l.stream().map(Oferta::copia).toList(); }

    // ---------- Busca do portal de afiliados ----------

    private static final String BUSCA = "https://www.mercadolivre.com.br/affiliate-program/api/hub/search?is_affiliate=true";
    private static final long BUSCA_VALE_MS = 20 * 60_000L;
    private static final long BUSCA_INTERVALO_MS = 1500;
    private static final int MAX_BUSCAS = 400;
    private record Guardada(long em, List<Oferta> ofertas) {}
    private final Object buscaTrava = new Object();
    private final LinkedHashMap<String, Guardada> buscas = new LinkedHashMap<>();
    private long buscaPausaAte = 0, ultimaBusca = 0;
    private String buscaPausaMsg = "";

    /**
     * Busca de ofertas pela mesma busca que o afiliado usa logado no portal (pedido do usuário em 2026-12-09: Mercado
     * Livre só pela sessão de cookies, sem App ID/Secret): por termo e/ou categoria (MLB...), com preço, desconto e
     * comissão. O portal devolve uma página só (~18 ofertas) por termo. Para não parecer robô: uma chamada por vez,
     * 1,5 s entre elas, o mesmo termo só é consultado de novo depois de 20 min; se o Mercado Livre limitar (403/429)
     * para por 10 min, e se pedir verificação (captcha) para por 6 h. Falha vira IllegalStateException com o motivo.
     */
    public List<Oferta> procura(String termo, String categoria) {
        String cookies = cookies(), tag = etiqueta();
        if (cookies.isEmpty() || tag.isEmpty()) throw new IllegalStateException("Sessão de afiliado do Mercado Livre não cadastrada: cole os cookies e a etiqueta em Configurações.");
        String t = termo == null ? "" : termo.strip();
        if (t.length() > 100) t = t.substring(0, 100);
        String cat = categoria != null && categoria.strip().matches("(?i)MLB\\d+") ? categoria.strip().toUpperCase(Locale.ROOT) : "";
        if (t.isEmpty() && cat.isEmpty()) throw new IllegalStateException("Informe uma palavra-chave ou categoria para buscar no Mercado Livre.");
        String chave = t.toLowerCase(Locale.ROOT) + "|" + cat;
        synchronized (buscaTrava) {
            long agora = System.currentTimeMillis();
            Guardada g = buscas.get(chave);
            if (g != null && agora - g.em < BUSCA_VALE_MS) return copias(g.ofertas);
            if (agora < buscaPausaAte) throw new IllegalStateException(buscaPausaMsg);
            long espera = ultimaBusca + BUSCA_INTERVALO_MS - agora;
            if (espera > 0) { try { Thread.sleep(espera); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("Busca do Mercado Livre interrompida."); } }
            Map<String, Object> corpo = new LinkedHashMap<>();
            corpo.put("search", t);
            corpo.put("filters", cat.isEmpty() ? List.of() : List.of(Map.of("id", "category", "value", cat)));
            corpo.put("offset", 0);
            Http.Resposta r;
            synchronized (chamada) {
                acerta(cookies, tag);
                if (estado == Estado.VENCIDA) throw new IllegalStateException(VENCIDA_MSG);
                r = Http.postJsonSemRedirect(BUSCA, corpo, cabecalhos(true));
                ultimaBusca = System.currentTimeMillis();
                if (r.status() == 401 || (foiParaLogin(r) && !pedeVerificacao(r))) { marca(Estado.VENCIDA, VENCIDA_MSG); throw new IllegalStateException(VENCIDA_MSG); }
            }
            if (pedeVerificacao(r)) throw pausaBusca(VITRINE_PAUSA_MS, "O Mercado Livre pediu verificação (captcha) na busca do portal de afiliados: abra o portal no navegador e confirme; tento de novo em 6 h.");
            if (r.status() == 403 || r.status() == 429) throw pausaBusca(PAUSA_ERRO_MS, "O Mercado Livre limitou a busca do portal de afiliados (" + r.status() + "): tento de novo em 10 minutos.");
            if (!r.ok()) throw new IllegalStateException("A busca do portal de afiliados do Mercado Livre respondeu " + r.status() + ".");
            List<Oferta> l = leVitrine(r.corpo());
            for (Oferta o : l) o.vitrine = false; // veio de busca pelo termo: filtro normal
            buscas.put(chave, new Guardada(System.currentTimeMillis(), l));
            Iterator<String> it = buscas.keySet().iterator();
            while (buscas.size() > MAX_BUSCAS && it.hasNext()) { it.next(); it.remove(); }
            return copias(l);
        }
    }

    private IllegalStateException pausaBusca(long ms, String msg) {
        buscaPausaAte = System.currentTimeMillis() + ms;
        buscaPausaMsg = msg;
        log.warn("[ml-afiliado] {}", msg);
        return new IllegalStateException(msg);
    }

    private static boolean pedeVerificacao(Http.Resposta r) {
        String l = r.cabecalho("location");
        return r.status() >= 300 && r.status() < 400 && l != null && (l.contains("captcha") || l.contains("verification"));
    }

    /** Acha na página cada cartão de produto ({"unique_id": ... }) e monta a oferta. Cartão sem preço fica de fora. */
    static List<Oferta> leVitrine(String html) {
        List<Oferta> out = new ArrayList<>();
        if (html == null) return out;
        Set<String> vistos = new HashSet<>();
        int de = 0;
        while (true) {
            int i = html.indexOf("{\"unique_id\":\"", de);
            if (i < 0) break;
            int fim = fimDoObjeto(html, i);
            if (fim < 0) break;
            de = fim;
            try {
                Oferta o = cartao(Texto.mapa(Http.JSON.readValue(html.substring(i, fim), Object.class)));
                if (o != null && vistos.add(o.itemId)) out.add(o);
            } catch (Exception ignorado) { /* cartão em formato inesperado: pula */ }
        }
        return out;
    }

    /** Posição logo depois da chave que fecha o objeto JSON aberto em "inicio" (respeita textos e escapes). */
    private static int fimDoObjeto(String s, int inicio) {
        int nivel = 0;
        boolean texto = false;
        for (int i = inicio; i < s.length() && i - inicio < 200_000; i++) {
            char c = s.charAt(i);
            if (texto) { if (c == '\\') i++; else if (c == '"') texto = false; continue; }
            if (c == '"') texto = true;
            else if (c == '{') nivel++;
            else if (c == '}' && --nivel == 0) return i + 1;
        }
        return -1;
    }

    private static Oferta cartao(Map<String, Object> c) {
        Map<String, Object> meta = Texto.mapa(c.get("metadata"));
        String url = Texto.str(meta.get("url"));
        if (url == null || url.isBlank()) return null;
        url = url.strip().replaceFirst("^https?://", "");
        String productUrl = "https://" + url;
        if (!ehMercadoLivre(productUrl)) return null;
        Oferta o = new Oferta();
        o.vitrine = true;
        o.marketplace = "MERCADO_LIVRE";
        o.productUrl = productUrl;
        for (String k : List.of("product_id", "user_product_id", "id")) {
            String v = Texto.str(meta.get(k));
            if (v != null && !v.isBlank()) { o.itemId = v.strip(); break; }
        }
        if (o.itemId == null) return null;
        List<Object> fotos = Texto.lista(Texto.mapa(c.get("pictures")).get("pictures"));
        String foto = fotos.isEmpty() ? null : Texto.str(Texto.mapa(fotos.get(0)).get("id"));
        if (foto != null && foto.matches("[0-9A-Za-z_-]+")) o.imageUrl = "https://http2.mlstatic.com/D_NQ_NP_" + foto + "-O.jpg";
        String rotulo = null;
        for (Object x : Texto.lista(c.get("components"))) {
            Map<String, Object> comp = Texto.mapa(x);
            String id = Texto.str(comp.get("id"));
            if ("title".equals(id)) o.title = Texto.corta(Texto.str(Texto.mapa(comp.get("title")).get("text")), 200);
            else if ("price".equals(id)) {
                Map<String, Object> p = Texto.mapa(comp.get("price"));
                o.price = Texto.positivo(Texto.mapa(p.get("current_price")).get("value"));
                Double antes = Texto.positivo(Texto.mapa(p.get("previous_price")).get("value"));
                if (antes != null && o.price != null && antes > o.price) o.oldPrice = antes;
                rotulo = Texto.str(Texto.mapa(p.get("discount_label")).get("text"));
            } else if ("affiliates_commission_chip".equals(id)) {
                Double pc = numero(Texto.str(Texto.mapa(Texto.mapa(comp.get("chip")).get("label")).get("text")), "(\\d+(?:[.,]\\d+)?)\\s*%");
                if (pc != null) o.commissionRate = pc;
            } else if ("review_compacted".equals(id)) {
                String tudo;
                try { tudo = Http.JSON.writeValueAsString(comp); } catch (Exception e) { tudo = ""; }
                Double nota = numero(tudo, "\"text\":\"(\\d[.,]\\d)\"");
                if (nota != null && nota <= 5) o.rating = nota;
                Matcher v = Pattern.compile("\\+?\\s*(\\d+)\\s*(mil)?\\s*vendidos", Pattern.CASE_INSENSITIVE).matcher(tudo);
                if (v.find()) o.sales = Double.parseDouble(v.group(1)) * (v.group(2) != null ? 1000 : 1);
            }
        }
        if (o.title == null || o.title.isBlank() || o.price == null) return null;
        if (o.oldPrice != null) o.discountPercent = (int) Math.round((1 - o.price / o.oldPrice) * 100);
        else {
            // "48% OFF no Pix": o preço mostrado já é o com desconto; o "de" sai da porcentagem.
            Double pc = numero(rotulo, "(\\d{1,2})\\s*%\\s*OFF");
            if (pc != null && pc > 0 && pc < 95) { o.discountPercent = pc.intValue(); o.oldPrice = Math.round(o.price / (1 - pc / 100) * 100) / 100.0; }
        }
        if (o.commissionRate != null) o.commissionValue = Math.round(o.price * o.commissionRate) / 100.0;
        return o;
    }

    private static Double numero(String s, String re) {
        if (s == null) return null;
        Matcher m = Pattern.compile(re, Pattern.CASE_INSENSITIVE).matcher(s);
        try { return m.find() ? Double.valueOf(m.group(1).replace(',', '.')) : null; } catch (NumberFormatException e) { return null; }
    }

    // ---------- Cache em disco (dados\ml-links.json) ----------

    private static Path arquivo() { return DotEnv.raiz().resolve("dados").resolve("ml-links.json"); }

    private void leCache() {
        if (cacheLido) return;
        cacheLido = true;
        try {
            Path f = arquivo();
            if (!Files.isRegularFile(f)) return;
            Object j = Http.JSON.readValue(Files.readString(f, StandardCharsets.UTF_8), Object.class);
            if (j instanceof Map<?, ?> m) m.forEach((k, v) -> { if (v instanceof String s && ehLinkDeAfiliado(s)) cache.put(String.valueOf(k), s); });
        } catch (Exception e) {
            log.warn("[ml-afiliado] não consegui ler o cache de links: {}", e.getMessage());
        }
    }

    private String doCache(String tag, String url) {
        synchronized (cache) { leCache(); return cache.get(tag + "|" + url); }
    }

    private void guarda(String tag, Map<String, String> novos) {
        synchronized (cache) {
            leCache();
            novos.forEach((u, l) -> cache.put(tag + "|" + u, l));
            Iterator<String> it = cache.keySet().iterator();
            while (cache.size() > MAX_CACHE && it.hasNext()) { it.next(); it.remove(); }
            try {
                Path f = arquivo();
                Files.createDirectories(f.getParent());
                Path tmp = f.resolveSibling("ml-links.json.tmp");
                Files.writeString(tmp, Http.JSON.writeValueAsString(cache), StandardCharsets.UTF_8);
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                log.warn("[ml-afiliado] não consegui gravar o cache de links: {}", e.getMessage());
            }
        }
    }

    // ---------- Teste e situação ----------

    /** "Testar conexão": gera um link de verdade com a sessão e a etiqueta salvas. */
    public Map<String, Object> testa() {
        if (cadastrada()) links(List.of(URL_TESTE), true);
        return situacao();
    }

    /** O que o painel mostra no card do Mercado Livre (nunca os cookies). */
    public Map<String, Object> situacao() {
        String cookies = cookies(), tag = etiqueta();
        String tagCampo = cfg.get("ML_AFFILIATE_TAG");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cookies", !cookies.isEmpty());
        m.put("cookieCount", contaCookies(cookies));
        m.put("tag", tag);
        m.put("tagSource", tag.isEmpty() ? "" : tagCampo != null && !tagCampo.isBlank() ? "campo" : "sufixo");
        String st, msg;
        // Sem trava: a tela não pode ficar esperando uma chamada ao gerador que esteja em andamento.
        boolean atual = !cookies.isEmpty() && !tag.isEmpty() && Hex.sha256(cookies + "|" + tag).equals(digital);
        if (cookies.isEmpty()) { st = "none"; msg = "Sessão não cadastrada: os links saem com o ID de afiliado (sufixo), como sempre."; }
        else if (tag.isEmpty()) { st = "none"; msg = "Falta a etiqueta de afiliado para gerar o link oficial."; }
        else if (!atual || estado == Estado.DESCONHECIDA) { st = "unknown"; msg = "Sessão cadastrada, ainda não conferida. Clique em \"Testar conexão\"."; }
        else { st = estado == Estado.VALIDA ? "ok" : estado == Estado.VENCIDA ? "expired" : "error"; msg = mensagem; }
        m.put("state", st);
        m.put("message", msg);
        m.put("checkedAt", atual && conferidoEm != null ? conferidoEm.toString() : null);
        m.put("sampleLink", atual && estado == Estado.VALIDA ? ultimoLink : null);
        return m;
    }

    /** Confere a sessão sozinho: 2 min depois de abrir e a cada 6 h. Vencida aparece no card do Mercado Livre. */
    @Scheduled(fixedDelay = 6 * 60 * 60_000L, initialDelay = 120_000)
    public void confere() {
        try { if (cadastrada()) testa(); }
        catch (RuntimeException e) { log.warn("[ml-afiliado] conferência da sessão falhou: {}", e.getMessage()); }
    }
}
