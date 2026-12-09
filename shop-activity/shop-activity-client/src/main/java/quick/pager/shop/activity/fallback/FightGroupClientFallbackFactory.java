package quick.pager.shop.activity.fallback;

import org.springframework.cloud.openfeign.FallbackFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import quick.pager.shop.activity.client.AssembleClient;

/**
 * 拼团活动
 *
 * @author XU CAIXIAO
 */
@Slf4j
@Component
public class FightGroupClientFallbackFactory implements FallbackFactory<AssembleClient> {

    @Override
    public AssembleClient create(Throwable cause) {
        return null;
    }
}
