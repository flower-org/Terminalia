#!/bin/sh
# Creates certificates, a recording key and an example import file for development. Not for production.
# Usage: scripts/dev-setup.sh [DIRECTORY]    (default: dev)
set -eu
umask 077
dir=${1:-dev}
here=$(cd "$(dirname "$0")/.." && pwd)
if [ -e "$dir/server.key" ]; then
  echo "$dir already holds certificates; delete it to start over" >&2
  exit 1
fi
mkdir -p "$dir"

ca() { # name, common name
  openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj "/CN=$2" \
    -keyout "$dir/$1.key" -out "$dir/$1.crt" 2>/dev/null
}
issue() { # name, common name, CA, extended key usage, SAN
  openssl req -newkey rsa:2048 -nodes -subj "/CN=$2" -keyout "$dir/$1.key" -out "$dir/$1.csr" 2>/dev/null
  printf 'basicConstraints=critical,CA:FALSE\nextendedKeyUsage=%s\nsubjectAltName=%s\n' "$4" "$5" > "$dir/$1.ext"
  openssl x509 -req -in "$dir/$1.csr" -CA "$dir/$3.crt" -CAkey "$dir/$3.key" -set_serial "0x$(openssl rand -hex 8)" \
    -days 90 -extfile "$dir/$1.ext" -out "$dir/$1.crt" 2>/dev/null
  rm "$dir/$1.csr" "$dir/$1.ext"
}

ca server-ca "Terminalia development server CA"
ca client-ca "Terminalia development client CA"
issue server localhost server-ca serverAuth "DNS:localhost,IP:127.0.0.1"
for user in alice bob; do
  issue "$user" "$user" client-ca clientAuth "email:$user@example.com"
  # To import into a browser
  openssl pkcs12 -export -in "$dir/$user.crt" -inkey "$dir/$user.key" -name "$user" -passout pass:terminalia -out "$dir/$user.p12"
done

openssl rand -base64 32 > "$dir/recordings.key"
mkdir "$dir/secrets"
echo "demo-$(openssl rand -hex 16)" > "$dir/secrets/demo-token"
sed "s/@ACCOUNT@/$(id -un)/" "$here/examples/dev-tools.yaml" > "$dir/tools.yaml"
echo "Created $dir. Browser certificates: $dir/alice.p12 and $dir/bob.p12, password: terminalia"
