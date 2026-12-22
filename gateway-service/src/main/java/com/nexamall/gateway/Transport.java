package com.nexamall.gateway;

import java.nio.file.Path;
import java.util.Map;
import javax.net.ssl.SSLParameters;
import com.nexamall.access.ServiceTls;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods=false)
class Transport {
    @Bean
    HttpClientCustomizer internalClient(@Value("${IDENTITY_PORT:9081}") int identity, @Value("${ORDER_PORT:0}") int orderPort,
            @Value("${ORDER_ALT_PORT:0}") int alternate) throws Exception {
        var path=Path.of(System.getenv("NM_TLS_DIR"));
        var roles=alternate>0 ? Map.of(identity,"identity",orderPort,"trade",alternate,"trade")
                : orderPort==0 ? Map.of(identity,"identity") : Map.of(identity,"identity",orderPort,"trade");
        var context=SslContextBuilder.forClient().sslProvider(SslProvider.JDK)
                .keyManager(ServiceTls.keys(path,"gateway"))
                .trustManager(ServiceTls.upstream(path,roles))
                .protocols("TLSv1.3").build();
        return client->client.disableRetry(true).secure(spec->spec.sslContext(context)
                .handshakeTimeout(java.time.Duration.ofSeconds(2)).handlerConfigurator(handler->{
                    SSLParameters parameters=handler.engine().getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    handler.engine().setSSLParameters(parameters);
                }));
    }
}
