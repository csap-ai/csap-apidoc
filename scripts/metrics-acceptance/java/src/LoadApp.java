package acceptance;

import java.util.concurrent.atomic.AtomicLong;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 接口监控验收用的示例服务,Spring Boot 2 / 3 通用。耗时分布固定:每 100 个请求 90 个 200ms、8 个 600ms、2 个 1600ms;错误接口 400ms。 */
@SpringBootApplication
@RestController
public class LoadApp {

    private final AtomicLong seq = new AtomicLong();

    public static void main(String[] args) {
        SpringApplication.run(LoadApp.class, args);
    }

    @GetMapping("/accept/mix/{id}")
    public String mix(@PathVariable("id") String id) throws InterruptedException {
        long n = seq.getAndIncrement() % 100;
        Thread.sleep(n < 90 ? 200 : n < 98 ? 600 : 1600);
        return "ok";
    }

    @GetMapping("/accept/fail500")
    public ResponseEntity<String> fail500() throws InterruptedException {
        Thread.sleep(400);
        return ResponseEntity.status(500).body("no");
    }

    @GetMapping("/accept/fail400")
    public ResponseEntity<String> fail400() throws InterruptedException {
        Thread.sleep(400);
        return ResponseEntity.status(400).body("no");
    }

    @GetMapping("/accept/fast")
    public String fast() {
        return "ok";
    }
}
