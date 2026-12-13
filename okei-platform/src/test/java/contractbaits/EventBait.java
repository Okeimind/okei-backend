package contractbaits;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca da consulta de evento. O contrato tem só {@code GET /events/{id}}; o {@code DELETE} é o
 * método a mais. O {@code GET} com o id {@code extra} devolve um campo fora do contrato; com outro
 * id, devolve só campos do contrato.
 */
@RestController
public class EventBait {

  public static final String EXTRA_FIELD_ID = "extra";

  @GetMapping("/v1/events/{id}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public Map<String, Object> read(@PathVariable String id) {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("id", id);
    event.put("type", "signer.signed");
    event.put("sequence", 4);
    event.put("occurred_at", "2026-12-11T17:03:22Z");
    if (EXTRA_FIELD_ID.equals(id)) {
      event.put("internal_note", "campo que o contrato não declara");
    }
    return event;
  }

  @DeleteMapping("/v1/events/{id}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable String id) {
    // isca: o contrato não tem esta operação
  }
}
