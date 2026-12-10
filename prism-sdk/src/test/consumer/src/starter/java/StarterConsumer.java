import io.github.silbaram.prism.core.targeting.TargetingEvaluator;
import io.github.silbaram.prism.core.targeting.TargetingRule;
import io.github.silbaram.prism.core.targeting.UserContext;
import io.github.silbaram.prism.sdk.PrismExperimentClient;
import java.util.Map;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

@EnableAutoConfiguration
public class StarterConsumer {
    public static void main(String[] args) {
        try (var context = new SpringApplicationBuilder(StarterConsumer.class).run(
                "--prism.client.url=http://127.0.0.1",
                "--prism.client.evaluation-mode=REMOTE",
                "--prism.client.api-key=consumer-test-api-key-0123456789abcdef")) {
            context.getBean(PrismExperimentClient.class);
            var evaluator = context.getBean(TargetingEvaluator.class);
            var rule = new TargetingRule("prism:v1:{\"attribute\":\"country\",\"op\":\"eq\",\"value\":\"KR\"}");
            if (!evaluator.evaluate(rule, new UserContext(Map.of("country", "KR"))) ||
                    evaluator.evaluate(rule, new UserContext(Map.of("country", "JP")))) {
                throw new AssertionError("Published starter did not evaluate the targeting rule");
            }
        }
    }
}
