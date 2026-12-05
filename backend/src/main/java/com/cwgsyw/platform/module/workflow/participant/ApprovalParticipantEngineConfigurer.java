package com.cwgsyw.platform.module.workflow.participant;

import org.flowable.common.engine.api.delegate.event.FlowableEngineEventType;
import org.flowable.common.engine.api.delegate.event.FlowableEventListener;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.flowable.spring.boot.EngineConfigurationConfigurer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 在流程引擎上注册 {@link ApprovalParticipantTaskListener}，只监听任务创建事件。 */
@Component
public class ApprovalParticipantEngineConfigurer implements EngineConfigurationConfigurer<SpringProcessEngineConfiguration> {

    private final ApprovalParticipantTaskListener listener;

    public ApprovalParticipantEngineConfigurer(ApprovalParticipantTaskListener listener) {
        this.listener = listener;
    }

    @Override
    public void configure(SpringProcessEngineConfiguration configuration) {
        register(configuration.getTypedEventListeners(), configuration::setTypedEventListeners, listener);
    }

    static void register(Map<String, List<FlowableEventListener>> current,
                         java.util.function.Consumer<Map<String, List<FlowableEventListener>>> setter,
                         FlowableEventListener listener) {
        Map<String, List<FlowableEventListener>> typed = current == null ? new HashMap<>() : new HashMap<>(current);
        String key = FlowableEngineEventType.TASK_CREATED.name();
        List<FlowableEventListener> listeners = new ArrayList<>(typed.getOrDefault(key, List.of()));
        if (!listeners.contains(listener)) listeners.add(listener);
        typed.put(key, listeners);
        setter.accept(typed);
    }
}
