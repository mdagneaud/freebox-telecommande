#!/bin/sh
# Crée la clé de signature de l'appli (une seule fois) et la confie à GitHub.
# La clé reste aussi dans ~/.config/freebox-telecommande : la garder précieusement,
# sans elle les futures versions ne pourront plus s'installer par-dessus l'ancienne.
set -e
D="$HOME/.config/freebox-telecommande"
mkdir -p "$D" && chmod 700 "$D"
if [ ! -f "$D/signature.p12" ]; then
  PASS=$(openssl rand -hex 24)
  printf '%s' "$PASS" > "$D/signature-motdepasse.txt"
  openssl req -x509 -newkey rsa:3072 -sha256 -days 10950 -nodes \
    -subj "/CN=Telecommande Freebox" -keyout "$D/cle.pem" -out "$D/cert.pem" 2>/dev/null
  openssl pkcs12 -export -inkey "$D/cle.pem" -in "$D/cert.pem" -name telecommande \
    -out "$D/signature.p12" -passout "pass:$PASS" \
    -keypbe AES-256-CBC -certpbe AES-256-CBC -macalg sha256
  rm "$D/cle.pem" "$D/cert.pem"
  chmod 600 "$D/signature.p12" "$D/signature-motdepasse.txt"
fi
base64 -w0 "$D/signature.p12" | gh secret set KEYSTORE_B64 --repo mdagneaud/freebox-telecommande
gh secret set KEYSTORE_PASSWORD --repo mdagneaud/freebox-telecommande < "$D/signature-motdepasse.txt"
echo "Clé de signature enregistrée sur GitHub."
