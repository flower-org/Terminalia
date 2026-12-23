package com.terminalia.web;

import com.terminalia.terminal.TerminalManager;
import com.terminalia.terminal.TerminalWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebConfig implements WebMvcConfigurer, WebSocketConfigurer {
  private final TerminalManager manager;

  public WebConfig(TerminalManager manager) {
    this.manager = manager;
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
  }
}
