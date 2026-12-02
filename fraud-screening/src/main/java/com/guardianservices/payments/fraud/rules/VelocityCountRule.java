package com.guardianservices.payments.fraud.rules;

import com.guardianservices.payments.fraud.config.FraudProperties;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** VELOCITY_COUNT: more than {@code maxCount} transfers from one debtor in 60 s. */
@Component
public class VelocityCountRule implements RuleEvaluator {

    public static final String TYPE = "VELOCITY_COUNT";

    private final VelocityCounter counter;
    private final int defaultMax;

    public VelocityCountRule(VelocityCounter counter, FraudProperties props) {
        this.counter = counter;
        this.defaultMax = props.velocity().maxPerMinute();
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
        int max = rule.params().path("maxCount").asInt(defaultMax);
        int count = counter.recentCount(ctx.debtorAccount(), ctx.now());
        return count > max ? Optional.of(count + " transfers in 60s > " + max) : Optional.empty();
    }
}
