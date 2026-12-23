package culture.web;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class CultureApplication {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Bean
    Clock applicationClock() {
        return Clock.system(SEOUL);
    }

    public static void main(String[] args) {
        SpringApplication.run(CultureApplication.class, args);
    }
}
