package com.demo.consumer;

import com.demo.client.TeamClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 消费方：TeamClient 来自别的仓打包的 jar（本项目源码里没有它的声明），构造注入 + 字段保存。 */
@RestController
public class TeamController {

    private final TeamClient teamClient;

    @Autowired
    public TeamController(TeamClient teamClient) {
        this.teamClient = teamClient;
    }

    @GetMapping("/team")
    public String get() {
        return teamClient.getUser(1L);
    }
}
