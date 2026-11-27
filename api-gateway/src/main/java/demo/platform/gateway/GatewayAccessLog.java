package demo.platform.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
class GatewayAccessLog implements GlobalFilter {
    private static final Logger log = LoggerFactory.getLogger(GatewayAccessLog.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var started = System.nanoTime();
        var request = exchange.getRequest();
        Route route = exchange.getRequiredAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return chain.filter(exchange)
                .doOnSuccess(ignored -> log.info("{} {} route={} status={} elapsedMs={}",
                        request.getMethod(), request.getPath(), route.getId(),
                        exchange.getResponse().getStatusCode(), elapsedMs(started)))
                .doOnError(error -> log.warn("{} {} route={} error={} elapsedMs={}",
                        request.getMethod(), request.getPath(), route.getId(),
                        error.getClass().getSimpleName(), elapsedMs(started)));
    }

    private long elapsedMs(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
