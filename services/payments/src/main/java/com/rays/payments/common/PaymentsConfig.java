package com.rays.payments.common;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
@EnableConfigurationProperties(PaymentsProperties.class)
public class PaymentsConfig {

    @Bean
    public PasswordEncoder passwordEncoder(PaymentsProperties properties) {
        int strength = properties.getAuth().getBcryptStrength();
        if (strength < 10 || strength > 15) {
            throw new IllegalArgumentException("payments.auth.bcrypt-strength must be between 10 and 15");
        }
        return new BCryptPasswordEncoder(strength);
    }
}
