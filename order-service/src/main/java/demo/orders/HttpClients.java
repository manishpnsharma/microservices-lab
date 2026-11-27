package demo.orders;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.web.client.RestClientBuilderConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class HttpClients {
    @Bean
    RestClient downstreamClient(RestClientBuilderConfigurer configurer,
                                        @Value("${downstream.connect-timeout}") Duration connectTimeout,
                                        @Value("${downstream.read-timeout}") Duration readTimeout) {
        var httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        // Boot supplies the observation registry for the outgoing HTTP spans.
        return configurer.configure(RestClient.builder()).requestFactory(requestFactory).build();
    }
}
