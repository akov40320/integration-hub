package local.hub;

import java.util.UUID;
import java.io.IOException;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    private final ObjectMapper json;

    Exchange(Tasks tasks, Peer peer, ObjectMapper json) {
        this.json = json;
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
                byte[] raw = response.header("X-Attempt-Id",work.attempt().toString())
                        .retrieve().body(byte[].class);
                receive(raw,work.id(),work);
            } catch (HttpClientErrorException.UnprocessableEntity rejected) {
                tasks.rejected(work);
            } catch (HttpClientErrorException.NotFound absent) {
                tasks.failed(work,check ? "ABSENT" : "UNCONFIRMED");
            } catch (HttpClientErrorException.Conflict mismatch) {
                tasks.failed(work,"CONFLICT");
            } catch (RestClientException unavailable) {
                tasks.failed(work,"UNCONFIRMED");
            }
        }
    }

    @PostMapping("/internal/results")
    void callback(@RequestHeader("Authorization") String auth,
                  @RequestHeader(value="X-Operation-Id", required=false) UUID hint,
                  @RequestBody(required=false) byte[] raw) {
        peer.authorize(auth);
        receive(raw,hint,null);
    }

    private void receive(byte[] raw, UUID expected, Tasks.Work work) {
        if (raw==null) raw=new byte[0];
        Peer.Result r;
        try {
            r=json.readValue(raw,Peer.Result.class);
        } catch (IOException malformed) {
            tasks.invalid(expected,raw,work);
            return;
        }
        if (r==null || r.operationId()==null || (expected!=null && !expected.equals(r.operationId()))) {
            tasks.invalid(expected,raw,work);
            return;
        }
        boolean accepted = r.version()==1 && r.number()==null && r.issuedAt()==null;
        boolean issued = r.version()==2 && r.number()!=null && r.number()>0 &&
                r.issuedAt()!=null && r.eventId()!=null;
        if (!accepted && !issued) {
            tasks.invalid(r.operationId(),raw,work);
            return;
        }
        tasks.apply(r,work==null ? "CALLBACK" : work.action(),work==null ? r.eventId() : work.attempt());
    }
}
