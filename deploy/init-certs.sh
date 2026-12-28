#!/bin/sh
# 生成自签名证书用于测试；生产环境请替换为正式 CA 证书
set -eu

DIR="$(cd "$(dirname "$0")" && pwd)/certs"
mkdir -p "$DIR"

if [ -f "$DIR/fullchain.pem" ] && [ -f "$DIR/privkey.pem" ]; then
  echo "证书已存在：$DIR"
  exit 0
fi

openssl req -x509 -nodes -newkey rsa:2048 -days 825 \
  -keyout "$DIR/privkey.pem" \
  -out "$DIR/fullchain.pem" \
  -subj "/C=CN/ST=Zhejiang/L=Taizhou/O=Injection/CN=injection-statistics-mes.local" \
  -addext "subjectAltName=DNS:injection-statistics-mes.local,IP:127.0.0.1"

chmod 600 "$DIR/privkey.pem"
echo "已生成自签名证书：$DIR/fullchain.pem"