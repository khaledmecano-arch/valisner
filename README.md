# Plevo Local (essai) — contrôle BLE sans serveur Rguardian

## Compiler
1. Installer Android Studio (Koala ou plus récent), JDK 17 inclus.
2. File > Open > dossier PlevoLocal, attendre la synchro Gradle (internet requis).
3. Brancher le téléphone (débogage USB) puis Run ▶, ou Build > Build APK(s).
   APK : app/build/outputs/apk/debug/app-debug.apk

## Utiliser
Scanner > toucher la valise dans la liste > attendre "Prêt." > tester les boutons.
Le journal montre toutes les trames (→ envoyé, ← reçu). Envoie-moi ce journal en cas de souci.

## Limites (version d'essai, NON testée sur une vraie valise)
- Commandes déduites du code décompilé de Plevo 4.7.0 : {01 00} déverrouiller,
  {01 01} verrouiller, {01 03} état, {02 00} balance. À confirmer au test.
- Unité du poids inconnue (valeur brute affichée).
- La valise a peut-être besoin d'un appairage Bluetooth Android préalable.
- Position : dernière position du téléphone au moment de la perte de connexion
  (la valise n'a pas de GPS). Carte OpenStreetMap, aucune clé requise.
- Proximité = force du signal (RSSI), estimation approximative.
