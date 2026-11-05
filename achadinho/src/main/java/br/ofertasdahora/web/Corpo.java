package br.ofertasdahora.web;

import java.util.Map;
import java.util.regex.Pattern;

/** Leitura e validação dos campos do JSON recebido (o que o zod fazia no Node). */
public final class Corpo {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private final Map<String, Object> dados;

    public Corpo(Map<String, Object> dados) { this.dados = dados == null ? Map.of() : dados; }

    public boolean tem(String campo) { return dados.get(campo) != null; }

    public String texto(String campo) {
        Object v = dados.get(campo);
        return v == null ? null : String.valueOf(v);
    }

    public String textoAparado(String campo) {
        String v = texto(campo);
        return v == null ? null : v.strip();
    }

    public String obrigatorio(String campo, int min, int max) {
        String v = textoAparado(campo);
        if (v == null || v.length() < min) throw ErroHttp.invalido(rotulo(campo) + " deve ter pelo menos " + min + " caracteres.");
        if (v.length() > max) throw ErroHttp.invalido(rotulo(campo) + " deve ter no máximo " + max + " caracteres.");
        return v;
    }

    public String email(String campo, boolean obrigatorio) {
        String v = textoAparado(campo);
        if (v == null || v.isEmpty()) {
            if (obrigatorio) throw ErroHttp.invalido("Informe o e-mail.");
            return null;
        }
        if (!EMAIL.matcher(v).matches()) throw ErroHttp.invalido("E-mail inválido.");
        return v.toLowerCase();
    }

    public String opcional(String campo, int min, int max) {
        String v = textoAparado(campo);
        if (v == null || v.isEmpty()) return null;
        return obrigatorio(campo, min, max);
    }

    public Boolean booleano(String campo) {
        Object v = dados.get(campo);
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(v));
    }

    public Integer inteiro(String campo) {
        Object v = dados.get(campo);
        if (v == null || String.valueOf(v).isBlank()) return null;
        try { return (int) Double.parseDouble(String.valueOf(v)); }
        catch (NumberFormatException e) { throw ErroHttp.invalido(rotulo(campo) + " deve ser um número."); }
    }

    public <E extends Enum<E>> E enumeracao(String campo, Class<E> tipo) {
        String v = textoAparado(campo);
        if (v == null || v.isEmpty()) return null;
        try { return Enum.valueOf(tipo, v); }
        catch (IllegalArgumentException e) { throw ErroHttp.invalido(rotulo(campo) + ": valor inválido."); }
    }

    /** Link só http(s): "C:/arquivo", "file:" e "javascript:" não passam. */
    public String url(String campo, boolean obrigatorio) {
        String v = textoAparado(campo);
        if (v == null || v.isEmpty()) {
            if (obrigatorio) throw ErroHttp.invalido("Informe o link (" + campo + ").");
            return null;
        }
        if (!v.matches("(?i)^https?://\\S+$")) throw ErroHttp.invalido("Use um link que comece com http:// ou https://.");
        return v;
    }

    /** Preço digitado em português ("5,69", "1.299,90") ou null. */
    public Double preco(String campo) { return br.ofertasdahora.util.Texto.precoBr(dados.get(campo)); }

    public java.util.List<String> listaTexto(String campo) { return br.ofertasdahora.util.Texto.listaTexto(dados.get(campo)); }

    public Map<String, Object> objeto(String campo) {
        Object v = dados.get(campo);
        return v instanceof Map<?, ?> ? br.ofertasdahora.util.Texto.mapa(v) : null;
    }

    /** O valor bruto do campo (para gravar JSON como veio). */
    public Object valor(String campo) { return dados.get(campo); }

    public Map<String, Object> bruto() { return dados; }

    private static String rotulo(String campo) {
        return switch (campo) {
            case "name" -> "O nome";
            case "password", "newPassword" -> "A senha";
            case "email" -> "O e-mail";
            default -> "O campo " + campo;
        };
    }
}
