/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.agent.skill;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Agent 技能配置（agent.skill 段）
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "agent.skill")
public class AgentSkillProperties {

    /**
     * 技能常驻：全部手册写进人设，技能解锁的工具开局可见，不挂 load_skill；账号权限与确认卡照常生效
     * 只给测评的按需加载对照组用，yaml 不配，由测评启动参数打开，生产保持按需加载
     */
    private boolean resident = false;
}
