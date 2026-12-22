package main

import (
	"crypto/rand"
	"fmt"
	"html/template"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sync"
	"time"

	"go.bug.st/serial"
)

// Only the desktop configuration page uses a local socket. The file API
// is served over the virtual connection and never listens on the PC LAN.
type panel struct {
	sync.Mutex
	Ports                     []string
	Port, Inbox, Share, Error string
	Started, Saved, Terminal  bool
	Events                    []string
	Nonce                     string
}

func (p *panel) Write(b []byte) (int, error) {
	p.Lock()
	defer p.Unlock()
	p.Events = append(p.Events, string(b))
	if len(p.Events) > 12 {
		p.Events = p.Events[1:]
	}
	return len(b), nil
}
func controlPanel(inbox, share string) {
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		log.Fatal(e)
	}
	path := "/" + rand.Text()
	host := l.Addr().String()
	url := "http://" + host + path
	p := &panel{Inbox: inbox, Share: share}
	if path, err := passwordFile(); err == nil {
		v, _ := configurePassword(path, "")
		p.Saved = len(v) > 0
	}
	if abs, e := filepath.Abs(inbox); e == nil {
		p.Inbox = abs
	}
	log.SetOutput(io.MultiWriter(os.Stderr, p))
	fmt.Println("ESP32S3 Hub client:", url)
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", url)
	case "linux":
		cmd = exec.Command("xdg-open", url)
	}
	if cmd != nil {
		go cmd.Run()
	}
	srv := http.Server{ReadHeaderTimeout: 5 * time.Second, WriteTimeout: 5 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != host || r.URL.Path != path {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		p.Lock()
		defer p.Unlock()
		p.Nonce = rand.Text()
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'nonce-"+p.Nonce+"'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'")
		if !p.Started {
			p.Ports, _ = serial.GetPortsList()
		}
		if r.Method == "POST" && !p.Started {
			r.Body = http.MaxBytesReader(w, r.Body, 8192)
			p.Port = r.PostFormValue("port")
			p.Inbox = r.PostFormValue("in")
			p.Share = r.PostFormValue("share")
			p.Terminal = r.PostFormValue("terminal") == "on"
			valid := false
			for _, name := range p.Ports {
				if p.Port == name {
					valid = true
				}
			}
			if !valid {
				p.Error = "Выберите подключённый порт"
			} else if s, err := newService(p.Inbox, p.Share, r.PostFormValue("password"), p.Terminal); err != nil {
				p.Error = err.Error()
			} else {
				p.Started = true
				p.Saved = len(s.key) > 0
				p.Error = ""
				go connect(p.Port, s)
				http.Redirect(w, r, path, 303)
				return
			}
		}
		page.Execute(w, p)
	})}
	log.Fatal(srv.Serve(l))
}

var page = template.Must(template.New("panel").Parse(`<!doctype html>
<html lang="ru"><meta charset="utf-8"><title>ESP32S3 Hub client</title>
{{if .Started}}<meta http-equiv="refresh" content="4">{{end}}
<style>
body{background:#0d1721;color:#e8f4f6;font:16px system-ui;margin:9vh auto;max-width:620px;padding:0 20px}
main{background:#182735;padding:26px;border-radius:20px}h1{font-size:36px;margin-bottom:8px}
small,b{color:#5de1e6}label,pre{color:#b4cad2}pre{white-space:pre-wrap;overflow-wrap:anywhere}
select,input,button{box-sizing:border-box;font:inherit;width:100%;margin:8px 0 18px;padding:12px;border:0;border-radius:8px}
input,select{background:#223848;color:white}button{background:#5de1e6;color:#0d1721;font-weight:bold;cursor:pointer}
input[type=checkbox]{width:auto;margin-right:8px;accent-color:#5de1e6}
</style>
<small>ESP32-S3　 /　 BLE + WI-FI</small><h1>ESP32S3 Hub client</h1>
<p>Приём файлов USB · LocalSend</p><main>
{{if .Started}}
<b>{{.Port}}</b><p>Приём: {{.Inbox}}<br>Доступ с телефона: {{if .Share}}{{.Share}}{{else}}выключен{{end}}</p>
{{if .Saved}}Пароль доступа к ПК сохранён.{{else}}Без пароля доступны BLE и LocalSend.{{end}}
<p>Терминал: {{if .Terminal}}<b>быстрые запросы и команды с подтверждением</b>{{else}}выключен{{end}}</p>
<pre>{{range .Events}}{{.}}{{end}}</pre>
<small>Для смены настроек перезапустите клиент.</small>
{{else}}
<p>{{.Error}}</p><form method="post">
<label>Порт ESP32<select name="port" required>{{range .Ports}}<option>{{.}}</option>{{else}}<option value="">Подключите плату и обновите страницу</option>{{end}}</select></label>
<label>Пароль для ESP32S3 Hub по Wi-Fi<input type="password" name="password" autocomplete="new-password" placeholder="{{if .Saved}}Сохранён • оставьте пустым или задайте новый{{else}}Задайте один раз • без него только BLE и LocalSend{{end}}"></label>
<label><input type="checkbox" id="reveal">Показать пароль</label>
<script nonce="{{.Nonce}}">document.getElementById('reveal').onchange=function(){this.form.elements.namedItem('password').type=this.checked?'text':'password'}</script>
<label>Папка автоприёма<input name="in" value="{{.Inbox}}" required></label>
<label>Папка для скачивания на телефон<input name="share" value="{{.Share}}" placeholder="Пусто — доступ выключен"></label>
<label><input type="checkbox" name="terminal" {{if .Terminal}}checked{{end}}>Терминал • требуется пароль клиента</label>
<p>Быстрые показатели доступны сразу, команды оболочки подтверждаются в консоли DPass.</p>
<button>Запустить мост</button></form>
<small>Для HID клиент не требуется. Для BLE содержимое общей папки доступно без ключа.</small>
{{end}}</main></html>`))
