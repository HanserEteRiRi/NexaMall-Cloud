package com.nexamall.gateway;

import java.nio.file.Path;
import java.util.HashMap;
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
            @Value("${ORDER_ALT_PORT:0}") int alternate, @Value("${MERCHANT_PORT:0}") int merchant) throws Exception {
        var path=Path.of(System.getenv("NM_TLS_DIR"));
        var roles=new HashMap<Integer,String>();
        roles.put(identity,"identity");
        if (alternate>0 && orderPort<=0) throw new IllegalArgumentException("Missing order port");
        for (int port:new int[]{orderPort,alternate,merchant}) {
            if (port==0) continue;
            if (port<0 || port>65535 || roles.putIfAbsent(port,port==merchant?"merchant":"trade")!=null)
                throw new IllegalArgumentException("Invalid or duplicate upstream port");
        }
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
