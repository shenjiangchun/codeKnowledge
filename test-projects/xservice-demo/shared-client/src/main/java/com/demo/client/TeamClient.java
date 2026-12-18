package com.demo.client;

import com.demo.api.UserApi;
import org.springframework.cloud.openfeign.FeignClient;

/** 提供方仓打包成 client jar 供消费方引入的 Feign 客户端（共享 client 模式）：源码不在消费方项目里。 */
@FeignClient(name = "user-service")
public interface TeamClient extends UserApi {
}
