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

package com.nageoffer.ai.ragent.security;

import cn.dev33.satoken.annotation.SaCheckRole;
import com.nageoffer.ai.ragent.admin.controller.DashboardController;
import com.nageoffer.ai.ragent.agent.controller.SystemSettingsController;
import com.nageoffer.ai.ragent.audit.controller.BizChangeLogController;
import com.nageoffer.ai.ragent.ingestion.controller.IngestionPipelineController;
import com.nageoffer.ai.ragent.ingestion.controller.IngestionTaskController;
import com.nageoffer.ai.ragent.knowledge.controller.KnowledgeBaseController;
import com.nageoffer.ai.ragent.knowledge.controller.KnowledgeChunkController;
import com.nageoffer.ai.ragent.knowledge.controller.KnowledgeDocumentController;
import com.nageoffer.ai.ragent.rag.controller.AgentProfileController;
import com.nageoffer.ai.ragent.rag.controller.AgentSkillController;
import com.nageoffer.ai.ragent.rag.controller.GraphController;
import com.nageoffer.ai.ragent.rag.controller.IntentTreeController;
import com.nageoffer.ai.ragent.rag.controller.QueryTermMappingController;
import com.nageoffer.ai.ragent.rag.controller.RagTraceController;
import com.nageoffer.ai.ragent.rag.eval.EvalController;
import com.nageoffer.ai.ragent.sample.controller.SampleQuestionController;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验后台管理 Controller 均强制要求 admin 角色，同时确保面向普通登录用户的只读接口不被误拦截。
 */
class AdminControllerRbacTest {

    @Test
    void allAdminControllersRequireAdminRole() {
        List<Class<?>> adminControllers = List.of(
                DashboardController.class,
                BizChangeLogController.class,
                IngestionPipelineController.class,
                IngestionTaskController.class,
                KnowledgeBaseController.class,
                KnowledgeDocumentController.class,
                KnowledgeChunkController.class,
                AgentProfileController.class,
                AgentSkillController.class,
                IntentTreeController.class,
                GraphController.class,
                RagTraceController.class,
                QueryTermMappingController.class,
                EvalController.class
        );

        for (Class<?> controller : adminControllers) {
            SaCheckRole checkRole = controller.getAnnotation(SaCheckRole.class);
            assertNotNull(checkRole, () -> controller.getSimpleName() + " 缺少 @SaCheckRole(\"admin\") 注解");
            assertTrue(Arrays.asList(checkRole.value()).contains("admin"),
                    () -> controller.getSimpleName() + " 未要求 admin 角色");
        }
    }

    @Test
    void sampleQuestionControllerProtectsAdminCrudWhileKeepingRandomPublicForLoggedInUsers() throws NoSuchMethodException {
        assertNull(SampleQuestionController.class.getAnnotation(SaCheckRole.class),
                "SampleQuestionController 不应类级拦截普通登录用户的 /sample-questions/random");

        Method randomMethod = SampleQuestionController.class.getMethod("listRandom", int.class);
        assertNull(randomMethod.getAnnotation(SaCheckRole.class),
                "普通用户欢迎页 /sample-questions/random 不应要求 admin 角色");

        for (Method method : SampleQuestionController.class.getDeclaredMethods()) {
            if ("listRandom".equals(method.getName()) || method.isSynthetic()) {
                continue;
            }
            SaCheckRole checkRole = method.getAnnotation(SaCheckRole.class);
            assertNotNull(checkRole, () -> "SampleQuestionController#" + method.getName() + " 缺少 @SaCheckRole(\"admin\")");
            assertTrue(Arrays.asList(checkRole.value()).contains("admin"));
        }
    }

    @Test
    void systemSettingsControllerProtectsFullSettingsWhileKeepingEngineEndpointAccessible() throws NoSuchMethodException {
        assertNull(SystemSettingsController.class.getAnnotation(SaCheckRole.class),
                "SystemSettingsController 不应类级拦截 /system/engine");

        Method engineMethod = SystemSettingsController.class.getMethod("engine");
        assertNull(engineMethod.getAnnotation(SaCheckRole.class),
                "普通登录用户初始化视图所需的 /system/engine 不应要求 admin 角色");

        Method settingsMethod = SystemSettingsController.class.getMethod("settings");
        SaCheckRole checkRole = settingsMethod.getAnnotation(SaCheckRole.class);
        assertNotNull(checkRole, "SystemSettingsController#settings 缺少 @SaCheckRole(\"admin\")");
        assertTrue(Arrays.asList(checkRole.value()).contains("admin"));
    }
}
