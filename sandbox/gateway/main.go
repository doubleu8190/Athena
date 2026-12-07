package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

func main() {
	healthcheck := flag.Bool("healthcheck", false, "run HTTP healthcheck against local gateway")
	flag.Parse()

	if *healthcheck {
		os.Exit(runHealthcheck())
	}

	cfg, err := LoadConfig()
	if err != nil {
		log.Fatalf("sandbox_gateway_config_error: %v", err)
	}

	dockerClient, err := NewDockerClient(cfg.DockerHost, cfg.DockerAPIVersion)
	if err != nil {
		log.Fatalf("sandbox_gateway_docker_client_error: %v", err)
	}

	executor := NewSandboxExecutor(cfg, dockerClient)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	// Clean up stale sandbox containers at startup and on a background ticker.
	if removed := executor.SweepOrphans(ctx); removed > 0 {
		log.Printf("sandbox_gc_startup_removed count=%d", removed)
	}
	go func() {
		ticker := time.NewTicker(cfg.GCInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				if removed := executor.SweepOrphans(ctx); removed > 0 {
					log.Printf("sandbox_gc_removed count=%d", removed)
				}
			}
		}
	}()

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           NewHTTPHandler(cfg, dockerClient, executor),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       60 * time.Second,
		WriteTimeout:      cfg.MaxTimeout + 45*time.Second,
		IdleTimeout:       90 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		log.Printf("sandbox_gateway_listening addr=%s image=%s oci_runtime=%s", cfg.ListenAddr, cfg.RuntimeImage, cfg.OCIRuntime)
		if listenErr := srv.ListenAndServe(); listenErr != nil && listenErr != http.ErrServerClosed {
			errCh <- listenErr
		}
	}()

	select {
	case listenErr := <-errCh:
		log.Fatalf("sandbox_gateway_server_error: %v", listenErr)
	case <-ctx.Done():
		log.Printf("sandbox_gateway_shutting_down")
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if shutErr := srv.Shutdown(shutdownCtx); shutErr != nil {
			log.Printf("sandbox_gateway_shutdown_error: %v", shutErr)
		}
	}
}

func runHealthcheck() int {
	listenAddr := strings.TrimSpace(os.Getenv("LISTEN_ADDR"))
	if listenAddr == "" {
		listenAddr = ":8090"
	}
	_, port, err := net.SplitHostPort(listenAddr)
	if err != nil || port == "" {
		port = "8090"
	}
	client := &http.Client{Timeout: 5 * time.Second}
	resp, err := client.Get(fmt.Sprintf("http://127.0.0.1:%s/health", port))
	if err != nil {
		return 1
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusOK {
		return 0
	}
	return 1
}
