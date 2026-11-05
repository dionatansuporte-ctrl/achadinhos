package br.ofertasdahora.web;

/** Erro com código HTTP, respondido como {"error": mensagem} (mesmo formato que o painel já entende). */
public class ErroHttp extends RuntimeException {
    public final int status;

    public ErroHttp(int status, String mensagem) {
        super(mensagem);
        this.status = status;
    }

    public static ErroHttp invalido(String m) { return new ErroHttp(400, m); }
    public static ErroHttp naoAutenticado(String m) { return new ErroHttp(401, m); }
    public static ErroHttp proibido(String m) { return new ErroHttp(403, m); }
    public static ErroHttp naoEncontrado(String m) { return new ErroHttp(404, m); }
    public static ErroHttp conflito(String m) { return new ErroHttp(409, m); }
}
