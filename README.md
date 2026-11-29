# Télécommande Freebox Pop

Page web de télécommande pour le Player Freebox Pop (Android TV), utilisable
depuis tous les téléphones connectés au Wi-Fi de la maison.

## Installation (une fois)

    sudo apt install python3-venv
    python3 -m venv .venv
    .venv/bin/pip install -r requirements.txt

## Lancement

    .venv/bin/python server.py

Ouvrir ensuite `http://<ip-de-cette-machine>:8080` sur un téléphone, puis
« Ajouter à l'écran d'accueil ».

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
