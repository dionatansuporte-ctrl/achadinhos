package br.ofertasdahora.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

/**
 * Respostas de erro no formato {"error": mensagem}. Erro inesperado NUNCA devolve detalhes internos
 * (SQL, nome de classe, mensagem do banco): vai só "Erro interno." e o detalhe fica no log.
 */
@RestControllerAdvice
public class TratadorDeErros {
    private static final Logger log = LoggerFactory.getLogger(TratadorDeErros.class);

    @ExceptionHandler(ErroHttpComDados.class)
    public ResponseEntity<Map<String, Object>> erroComDados(ErroHttpComDados e) {
        return ResponseEntity.status(e.status).body(e.dados);
    }

    @ExceptionHandler(ErroHttp.class)
    public ResponseEntity<Map<String, String>> erroHttp(ErroHttp e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.getMessage()));
    }

    /** Regras de negócio das lojas e serviços: as mensagens são escritas por nós, em português, para o painel. */
    @ExceptionHandler({IllegalStateException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> regra(RuntimeException e) {
        String m = e.getMessage();
        // Mensagem técnica (de biblioteca) não vai para a tela.
        if (m == null || m.isBlank() || m.length() > 400 || m.matches("(?s).*(SQL|jdbc|Exception|org\\.|java\\.|com\\.).*")) {
            log.warn("Regra recusada: {}", m);
            m = "Não foi possível concluir. Tente de novo.";
        }
        return ResponseEntity.status(400).body(Map.of("error", m));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String, String>> corpoInvalido(Exception e) {
        return ResponseEntity.status(400).body(Map.of("error", "Dados inválidos."));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, String>> metodo(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(405).body(Map.of("error", "Método não permitido."));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, String>> tipo(HttpMediaTypeNotSupportedException e) {
        return ResponseEntity.status(415).body(Map.of("error", "Envie os dados em JSON."));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> naoEncontrado(NoResourceFoundException e) {
        return ResponseEntity.status(404).body(Map.of("error", "Não encontrado."));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> geral(Exception e) {
        log.error("Erro interno", e);
        return ResponseEntity.status(500).body(Map.of("error", "Erro interno. Tente de novo em alguns instantes."));
    }
}
