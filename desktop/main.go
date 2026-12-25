package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"syscall"
	"time"
)

const appVersion = "0.5.2"

func defaultDataDir() string {
	if dir, err := os.UserConfigDir(); err == nil && dir != "" {
		return filepath.Join(dir, "BunkerPing")
	}
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		return filepath.Join(home, ".config", "BunkerPing")
	}
	return filepath.Join(".", "BunkerPing-data")
}

func openBrowser(url string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", url)
	case "darwin":
		cmd = exec.Command("open", url)
	default:
		cmd = exec.Command("xdg-open", url)
	}
	if err := cmd.Start(); err != nil {
		log.Printf("Не удалось открыть браузер автоматически: %v", err)
	}
}

func main() {
	addr := flag.String("addr", "127.0.0.1:47821", "локальный адрес веб-интерфейса (только loopback)")
	noBrowser := flag.Bool("no-browser", false, "не открывать браузер автоматически")
	dataDirFlag := flag.String("data", "", "папка локальных данных (по умолчанию в профиле пользователя)")
	showVersion := flag.Bool("version", false, "показать версию и выйти")
	flag.Parse()

	if *showVersion {
		fmt.Printf("BunkerPing Desktop %s\n", appVersion)
		return
	}
	if !isLoopbackHost(*addr) {
		log.Fatal("адрес должен быть loopback (127.0.0.1, localhost или ::1)")
	}
	dataDir := *dataDirFlag
	if dataDir == "" {
		dataDir = defaultDataDir()
	}
	store, err := NewStore(dataDir)
	if err != nil {
		log.Fatalf("Хранилище: %v", err)
	}
	tunnel := NewTunnel(dataDir)
	app := NewApp(store, tunnel, appVersion)
	handler := app.Handler()

	defaultAddr := "127.0.0.1:47821"
	ln, urlStr, err := listenLoopback(*addr)
	if err != nil && *addr == defaultAddr {
		ln, urlStr, err = listenLoopback("127.0.0.1:0")
	}
	if err != nil {
		log.Fatalf("Не удалось запустить локальный сервер: %v", err)
	}
	srv := newHTTPServer("", handler)

	errCh := make(chan error, 1)
	go func() {
		errCh <- srv.Serve(ln)
	}()
	log.Printf("BunkerPing Desktop %s: %s", appVersion, urlStr)
	if !*noBrowser {
		openBrowser(urlStr)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	select {
	case err := <-errCh:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("Сервер остановлен: %v", err)
		}
	case <-sigCh:
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	}
}
