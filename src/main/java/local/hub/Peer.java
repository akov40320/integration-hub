package local.hub;

import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@Component
class Peer {
    record Request(String title, String content) {}
    record Result(UUID operationId, long version, Long number, Instant issuedAt, UUID eventId) {}

    final RestClient http;
    private final String authorization;

    Peer(@Value("${service.token}") String token, @Value("${peer.url}") String url) {
        if (token.isBlank()) throw new IllegalStateException("Missing service token");
        authorization = "Bearer " + token;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(4000);
        http = RestClient.builder().baseUrl(url).requestFactory(factory)
                .defaultHeader("Authorization", authorization).build();
    }

    void authorize(String header) {
        if (!authorization.equals(header)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
}
