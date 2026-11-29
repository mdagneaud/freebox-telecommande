# Télécommande Freebox Pop

Page web de télécommande pour le Player Freebox Pop (Android TV), utilisable
depuis tous les téléphones connectés au Wi-Fi de la maison.

## Installation (une fois)

    sudo apt install python3-venv
    python3 -m venv .venv
    .venv/bin/pip install -r requirements.txt

## Lancement

    .venv/bin/python server.py

## Utilisation sur les téléphones (Android, Chrome)

Ouvrir **https://mdagneaud.github.io/freebox-telecommande/** depuis le Wi-Fi
de la maison, accepter l'accès aux « appareils du réseau local », puis
« Ajouter à l'écran d'accueil ».

La page publiée sur GitHub Pages (dossier `docs/`) appelle le serveur de la
maison à l'adresse `http://192.168.0.34:8080`. Pour une autre adresse :
`https://mdagneaud.github.io/freebox-telecommande/?serveur=192.168.0.50:8080`
(mémorisée sur le téléphone), ou le champ affiché quand le serveur est
injoignable. La page reste aussi servie directement par le serveur sur
`http://<ip-de-cette-machine>:8080`.

Au premier lancement : choisir le Player, puis saisir le code d'appairage
affiché sur la TV. Le certificat (`cert.pem`, `key.pem`) et l'adresse
(`config.json`) sont gardés : l'appairage n'est à faire qu'une fois.

## Démarrage automatique

Le serveur tourne comme service utilisateur systemd, lancé au démarrage du PC
(même sans session ouverte, grâce à `loginctl enable-linger`) :

    systemctl --user status freebox-telecommande     # état
    systemctl --user restart freebox-telecommande    # après une modification
    journalctl --user -u freebox-telecommande -f     # journaux
    systemctl --user disable --now freebox-telecommande   # désactiver

Fichier du service : `~/.config/systemd/user/freebox-telecommande.service`.

## Appli Android (sans PC)

Le dossier `android/` contient une appli qui parle directement au Player depuis
le téléphone : plus besoin du serveur. Aucune bibliothèque Google, pas de pub,
pas de compte, pas de Play Store. L'interface est la même page (`docs/`).

GitHub Actions construit l'APK à chaque modification et le publie dans les
versions du dépôt :
**https://github.com/mdagneaud/freebox-telecommande/releases/latest/download/telecommande-freebox.apk**

Signature : lancer une fois `android/creer-signature.sh` (crée la clé dans
`~/.config/freebox-telecommande/` et l'enregistre dans les secrets GitHub).
Sans elle, l'APK est signé avec une clé de test et les mises à jour ne
s'installent pas par-dessus l'ancienne version.
