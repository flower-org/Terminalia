package com.terminalia.web;

import com.terminalia.terminal.TerminalManager;
import com.terminalia.terminal.TerminalWebSocketHandler;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;

@Configuration
@EnableWebSocket
public class WebConfig implements WebMvcConfigurer, WebSocketConfigurer {
  private final TerminalManager manager;

  public WebConfig(TerminalManager manager) {
    this.manager = manager;
  }

  /** Requests are read as they are: without rounding numbers, or choosing between two values for the same name. */
  @Bean
  static JsonMapperBuilderCustomizer exactRequests() {
    return mapper ->
        mapper
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    // No allowed origins are set, so browsers may connect only from the gateway's own pages
    registry.addHandler(new TerminalWebSocketHandler(manager), "/ws/terminals/*");
  }

  @Override
  public void addViewControllers(ViewControllerRegistry registry) {
    registry.addViewController("/").setViewName("forward:/index.html");
    registry.addViewController("/terminals/{id}").setViewName("forward:/terminal.html");
    registry.addViewController("/recordings/{id}").setViewName("forward:/replay.html");
    // For admins: the API refuses everyone else, whatever the page asks
    registry.addViewController("/admin").setViewName("forward:/admin.html");
  }
}
