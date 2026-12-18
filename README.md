# Kalidroid

Chạy **Kali Linux thật (ARM64 NetHunter rootfs)** trực tiếp bên trong ứng dụng Android/Termux (AntiGem) ở chế độ không cần root thông qua `proot`, hỗ trợ cả **Terminal CLI**, **Web Terminal (`ttyd`)**, và **Desktop XFCE (`TigerVNC` + `noVNC`)**.

## Tính năng chính
- Sử dụng rootfs chính thức từ `kali.download/nethunter-images/current/rootfs/` và xác minh chữ ký SHA256.
- Không cần quyền root (`proot --link2symlink`).
- Tự động xử lý các file `/proc/*` bị Android SELinux chặn (`/proc/stat`, `/proc/uptime`, `/proc/loadavg`, `/proc/version`, `/proc/vmstat`) để `top`, `htop`, `free`, `apt`, `xfce4` hoạt động ổn định.
- Tích hợp sẵn launcher `kalidroid` cho CLI, VNC/noVNC Desktop (cổng `5901` / `6080`) và Web Terminal (cổng `7681`).

## Cài đặt nhanh

```bash
git clone https://github.com/nyxis292-sudo/Kalidroid.git
cd Kalidroid
chmod +x install.sh bin/kalidroid scripts/setup-kali-inner.sh
./install.sh --variant full --with-desktop
```

Các biến thể hỗ trợ (`--variant`):
- `full` (mặc định): Kali NetHunter Full ARM64 (~1.7 GB tải về)
- `nano`: Kali ARM64 Nano (~170 MB)
- `minimal`: Kali ARM64 Minimal (~120 MB)

## Cách sử dụng

```bash
# Mở shell Kali Linux thật
kalidroid

# Chạy một lệnh trực tiếp trong Kali
kalidroid exec apt update && kalidroid exec nmap --version

# Cài/kiểm tra lại XFCE + VNC + noVNC + Firefox ESR + Fastfetch bên trong Kali
kalidroid setup-desktop

# Cài bộ công cụ Kali mặc định (kali-linux-default) + Fastfetch
kalidroid install-tools

# Bật Desktop XFCE (VNC :5901 + noVNC http://127.0.0.1:6080/vnc.html)
kalidroid vnc start

# Bật Web Terminal (http://127.0.0.1:7681)
kalidroid web start

# Xem thông tin hệ thống và trạng thái dịch vụ
kalidroid info
```

## Ghi chú
- Thư mục `/sdcard` của Android được gắn sẵn tại `/sdcard` bên trong Kali (nếu ứng dụng có quyền truy cập bộ nhớ).
- Mật khẩu VNC mặc định là `kalidroid` (có thể đổi bằng `KALIDROID_VNC_PASSWORD` trước khi chạy `kalidroid vnc start` hoặc chạy `vncpasswd` bên trong Kali).
