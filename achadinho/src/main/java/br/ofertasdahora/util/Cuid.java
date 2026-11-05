package br.ofertasdahora.util;

import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Identificadores no mesmo formato que o Prisma gerava (cuid: 25 caracteres começando com "c"),
 * para as linhas novas ficarem iguais às antigas e caberem nas mesmas colunas.
 */
public final class Cuid {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final AtomicInteger CONTADOR = new AtomicInteger(RANDOM.nextInt(1_000_000));
    private static final String IMPRESSAO = pad(Long.toString(ProcessHandle.current().pid() % 1296, 36), 2)
            + pad(Integer.toString(RANDOM.nextInt(1296), 36), 2);

    private Cuid() {}

    public static String novo() {
        String tempo = pad(Long.toString(System.currentTimeMillis(), 36), 8);
        String contador = pad(Integer.toString(CONTADOR.getAndIncrement() % 1_679_616, 36), 4);
        String aleatorio = pad(Long.toString(Math.abs(RANDOM.nextLong()) % 2_821_109_907_456L, 36), 8);
        return "c" + tempo + contador + IMPRESSAO + aleatorio;
    }

    private static String pad(String s, int n) {
        if (s.length() >= n) return s.substring(s.length() - n);
        return "0".repeat(n - s.length()) + s;
    }
}
