package local.hub;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

@RestController
@Profile("hub")
class Exchange {
    private final Tasks tasks;
    private final Peer peer;

    Exchange(Tasks tasks, Peer peer) {
        this.tasks = tasks;
        this.peer = peer;
    }

    @Scheduled(fixedDelay = 350)
    public void dispatch() {
        for (int i=0; i<10; i++) {
            var work = tasks.take();
            if (work==null) return;
            boolean check = work.action().equals("CHECK");
            try {
                var response = check
                        ? peer.http.get().uri("/operations/{id}",work.id())
                        : peer.http.put().uri("/operations/{id}",work.id()).body(work.body());
                var result = response.header("X-Attempt-Id", work.attempt().toString())
                        .retrieve().body(Peer.Result.class);
                if (result==null || !work.id().equals(result.operationId())) {
                    tasks.failed(work,false);
                } else {
                    tasks.apply(result,work.action(),work.attempt());
                }
            } catch (HttpClientErrorException.NotFound absent) {
                tasks.failed(work,check);
            } catch (RestClientException unavailable) {
                tasks.failed(work,false);
            }
        }
    }

    @PostMapping("/internal/results")
    void callback(@RequestHeader("Authorization") String auth, @RequestBody Peer.Result result) {
        peer.authorize(auth);
        tasks.apply(result,"CALLBACK",result.eventId());
    }
}
