package br.ofertasdahora.web;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Limite de tentativas por chave (IP, e-mail...) numa janela de tempo, em memória.
 * Login e recuperação de senha sem limite deixariam testar senhas (ou códigos de 6 dígitos) sem parar.
 */
public class LimiteDeTentativas {
    private record Marca(int n, long ate) {}
    private final Map<String, Marca> marcas = new ConcurrentHashMap<>();
    private final int maximo;
    private final long janelaMs;

    public LimiteDeTentativas(int maximo, long janelaMs) {
        this.maximo = maximo;
        this.janelaMs = janelaMs;
    }

    /** Minutos que faltam para liberar, ou 0 se ainda pode tentar. */
    public int bloqueado(String chave) {
        limpar();
        Marca m = marcas.get(chave);
        long agora = System.currentTimeMillis();
        if (m != null && m.ate > agora && m.n >= maximo) return (int) Math.ceil((m.ate - agora) / 60_000.0);
        return 0;
    }

    public void registrar(String chave) {
        long agora = System.currentTimeMillis();
        marcas.compute(chave, (k, m) -> (m == null || m.ate < agora) ? new Marca(1, agora + janelaMs) : new Marca(m.n + 1, m.ate));
    }

    public void limpar(String chave) { marcas.remove(chave); }

    private void limpar() {
        if (marcas.size() < 1000) return;
        long agora = System.currentTimeMillis();
        marcas.entrySet().removeIf(e -> e.getValue().ate < agora);
    }

    public static ErroHttp muitasTentativas(int minutos) {
        return new ErroHttp(429, "Muitas tentativas. Espere " + minutos + " minuto(s) e tente de novo.");
    }
}
