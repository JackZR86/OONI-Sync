# AI_HANDOFF.md — Coordinamento ChatGPT / Gemini

Questo file è il punto di coordinamento condiviso per lo sviluppo di OONI-Sync. Va letto prima di iniziare ogni nuova attività che modifica il progetto.

## 1. Repository e fonte ufficiale

- Repository: `JackZR86/OONI-Sync`
- Branch di lavoro attuale: `main`
- Progetto Android: `android-backup/`
- Stack: Kotlin, Jetpack Compose, Material 3, MVVM, Room e Android SAF.
- La versione ufficiale del progetto è quella pubblicata nel branch GitHub `main`.
- Il workspace di Google AI Studio e gli ZIP esportati sono copie di lavoro/consegna: non sono aggiornamenti ufficiali finché le modifiche non sono state sincronizzate su GitHub.
- Non sovrascrivere, eliminare o riscrivere la cronologia Git. Non eseguire force push.

## 2. Ruoli

### Gemini / Google AI Studio — implementazione

- È il principale agente di implementazione: modifica il codice Android secondo le richieste approvate.
- Prima di modificare il progetto, sincronizza con GitHub (Pull) e verifica di lavorare sul commit più recente di `main`.
- Legge questo file e le specifiche/documenti pertinenti prima di intervenire.
- Mantiene il perimetro della fase concordata. Non introduce funzionalità ulteriori, migrazioni, modifiche di schema o refactoring non richiesti.
- Dopo le modifiche, esegue tutti i controlli realmente disponibili. Se mancano JDK, Android SDK, rete o credenziali, lo dichiara senza simulare esiti.
- Fornisce un riepilogo dei file modificati, motivazioni, test eseguiti e non eseguiti, problemi residui e SHA-256 dello ZIP se viene prodotto.
- Non afferma che test o build siano superati senza averli eseguiti.
- Quando il workspace è pronto, comunica che è necessario effettuare Push se la sincronizzazione non è automatica.

### ChatGPT — revisione indipendente e coordinamento

- Legge il codice effettivamente pubblicato su GitHub; non considera i soli report di Gemini o gli ZIP come prova dell'implementazione.
- Controlla i diff rispetto al commit di partenza, i punti critici, la coerenza con le specifiche e i risultati CI.
- Può pubblicare in questo file istruzioni, richieste di correzione e note di revisione per Gemini, evitando di trasferire lunghi messaggi tramite l'utente.
- Può proporre o applicare correzioni circoscritte quando appropriate e autorizzate; per modifiche architetturali, ampliamenti di perimetro o decisioni con impatto funzionale rilevante, sottopone prima la decisione all'utente.
- Non dichiara una fase verificata se i controlli richiesti non sono realmente riusciti.

### Utente — responsabile delle decisioni di prodotto

- Definisce requisiti e priorità e approva le decisioni funzionali rilevanti.
- Quando Google AI Studio richiede sincronizzazione manuale, esegue Pull prima del lavoro di Gemini e Push dopo aver esaminato/concluso il lavoro.
- Non deve modificare manualmente il codice né eseguire comandi Git/Gradle salvo richiesta esplicita e motivata.

## 3. Protocollo per ogni attività

1. **Prima di lavorare:** controllare il commit corrente di `main`, leggere questo file e individuare la baseline e le specifiche della fase.
2. **Allineamento:** in AI Studio eseguire Pull prima di iniziare, così il workspace non parte da una copia obsoleta. Non sovrascrivere modifiche locali non sincronizzate.
3. **Implementazione:** intervenire solo sui file necessari e mantenere la compatibilità con le fasi già approvate. Non cambiare dipendenze, Gradle, Kotlin, AGP, schema Room o configurazioni CI per comodità.
4. **Controlli:** eseguire test e build disponibili. Riportare i comandi effettivi e l'esito reale; distinguere errori di ambiente, errori di compilazione e test falliti.
5. **Consegna a GitHub:** quando le modifiche sono pronte, effettuare Push su `main` attraverso la sincronizzazione di AI Studio, salvo diversa istruzione. Comunicare all'utente che il Push è necessario quando non può essere eseguito automaticamente.
6. **Revisione:** ChatGPT verifica il nuovo commit e il diff su GitHub. Se rileva problemi, pubblica qui richieste di correzione precise oppure propone una correzione circoscritta.
7. **CI:** ogni Push su `main` avvia GitHub Actions. La verifica completa della build Android richiede il successo di entrambi:
   - `:app:testDebugUnitTest`
   - `:app:assembleDebug`
8. **Chiusura:** una fase è verificata soltanto quando codice, revisione e controlli richiesti sono coerenti. Un report di Gemini o uno ZIP valido non sostituiscono la CI.

## 4. Regole per leggere e gestire i fallimenti

- Conservare i log e i report dei test CI; identificare il test fallito e l'asserzione/causa precisa.
- Non rendere verdi i test eliminando asserzioni, abbassando la copertura o modificando le aspettative senza dimostrare che siano errate rispetto alle specifiche.
- Correggere il codice applicativo quando esiste un difetto funzionale; correggere il test quando il test non rappresenta il comportamento specificato.
- Dopo una correzione, rieseguire l'intera suite, non soltanto il singolo test, e poi la build APK.
- Non confondere "compilazione dei test riuscita" con "test superati".
- Non considerare una run di un commit precedente come prova del commit corrente.

## 5. Stato corrente e baseline ufficiale

- **Fasi implementate, pubblicate e verificate tramite CI:**
  - **Fase 1C.1 — Autenticazione Google Drive e gestione dell'associazione account**.
  - **Fase 1C.2 — Creazione e individuazione della cartella radice OONI-Sync su Google Drive**: consolidata, pubblicata su `main` e verificata tramite CI e test manuale.
- **Baseline ufficiale pubblicata su GitHub `main` (verificata da Run #28):** `385739cd526e809b2c6017dc99e56683f1befa09` (messaggio: `docs: update project handoff status`).
  - Commit del consolidamento Fase 1C.2 pubblicati su `main`:
    - `8ddcf61436a1c7d94b23983c87fe4e8a406d5e9b` — `chore: ignore local Android Studio files`
    - `b4c52dd3ddfcb810053fde6c718a3e6781df9d63` — `fix(drive): correct root folder lookup`
    - `5b3d22f7b57bea9709f36ee4bf18e2da0a454eab` — `fix(ui): improve root folder action layout`
    - `385739cd526e809b2c6017dc99e56683f1befa09` — `docs: update project handoff status`
  - Commit precedenti di riferimento:
    - `593e7b949d3ead90e2a77e65fd92bbe3f5f4013f` — `ci: fix debug keystore path and verify APK signature`
    - `fcc49bb2d4d4731b73530cba5c57403e9dc7dfdd` — `feat(drive): manage OONI-Sync backup root folder`
- **Database:**
  - Versione Room: 5.
  - Migrazione incrementale v4→v5: `MIGRATION_4_5`.
  - Schema esportato e versionato in: `android-backup/app/schemas/com.androidbackup.app.data.local.database.BackupDatabase/5.json`
  - Identity hash: `dbd7c352079f13b1038915443113af95`
  - Tabelle: 9, inclusa `linked_drive_account`.
- **Correzioni consolidate e pubblicate della Fase 1C.2:**
  - `android-backup/app/src/main/java/com/androidbackup/app/data/drive/DriveFolderClient.kt`:
    - Rimozione di `and sharedWithMe = false` dalla query Google Drive `files.list` (causa `HTTP 400 Invalid Value` sul parametro `q`).
    - Aggiunta di `ownedByMe` e `sharedWithMeTime` a `LIST_RESPONSE_FIELDS` con controllo fail-closed lato app (`ownedByMe` obbligatorio di tipo `Boolean`, `sharedWithMeTime` opzionale di tipo `String` se presente; esclusione di cartelle con `!ownedByMe || sharedWithMeTime != null`).
    - Diagnostica dettagliata degli errori HTTP in `extractApiErrorMessage` (`reason`, `location`, `locationType`).
  - `android-backup/app/src/test/java/com/androidbackup/app/data/drive/HttpDriveFolderClientTest.kt`:
    - Verifica esplicita dei parametri `q` e `fields` via helper `parseQueryParams`, aggiornamento delle fixture con `ownedByMe: true`, nuovi test su esclusione condivise/non possedute, conservazione cestino posseduto, paginazione mista e metadati mancanti/malformati, oltre ai test di diagnostica HTTP 400.
  - `android-backup/app/src/main/java/com/androidbackup/app/ui/components/DriveAccountCard.kt`:
    - Correzione grafica di `DriveRootFolderSection`: layout verticale `Column` con spaziatura di `8.dp` e `Modifier.fillMaxWidth()` sul pulsante `"Verifica o Crea Cartella"`.
  - `.gitignore`: aggiunte esclusioni locali per `/.idea/`, `/android-backup/.idea/`, `/android-backup/.gradle/`, `/android-backup/local.properties` e `/android-backup/gradle/gradle-daemon-jvm.properties`.
- **Verifiche locali e manuali completate:**
  - Test unitari locali (`:app:testDebugUnitTest`): **232 superati**, 0 fallimenti, 0 errori, 0 ignorati (20 report XML).
  - Build APK Debug locale (`:app:assembleDebug`): `BUILD SUCCESSFUL`.
  - Firma SHA-1 dell'APK Debug verificata con `apksigner`: `9A:86:F7:0F:9E:4C:2F:65:19:26:29:12:9B:E4:37:F8:8B:C5:AA:D1` (corrispondente alla chiave registrata in Google Cloud).
  - Verifica manuale su dispositivo Android reale e Google Drive: **riuscita** — creazione della cartella radice `OONI-Sync` al primo utilizzo; dopo la chiusura e la riapertura dell'app, OONI-Sync riconosce nuovamente la cartella radice e restituisce **lo stesso ID Google Drive**, senza creare duplicati.
- **Stato CI (GitHub Actions):**
  - **Run #28** (`Android CI`, Run ID: `51818534764`) su commit `385739cd526e809b2c6017dc99e56683f1befa09` (verifica consolidamento Fase 1C.2): **SUCCESS**.
    - Test unitari: job completato con successo.
    - Build `:app:assembleDebug`: `BUILD SUCCESSFUL`.
    - Verifica firma APK: **SUCCESS** (SHA-1 certificato APK: `9a86f70f9e4c2f65192629129be437f88bc5aad1`).
    - Artefatti caricati: `android-debug-apk` e `android-unit-test-reports`.
    - Link CI: https://github.com/JackZR86/OONI-Sync/actions/runs/51818534764
  - **Run #27** (Run ID: `48832872424`) su commit `593e7b949d3ead90e2a77e65fd92bbe3f5f4013f`: https://github.com/JackZR86/OONI-Sync/actions/runs/48832872424
  - **Run #24** (Run ID: `47632162895`) su commit `fcc49bb2d4d4731b73530cba5c57403e9dc7dfdd` (verifica storica Fase 1C.2): **SUCCESS**.
    - Test unitari: **225 superati**, 0 fallimenti, 0 errori, 0 ignorati (aggregando i 20 report XML caricati come artefatto).
    - Build: `:app:assembleDebug` SUCCESSFUL.
    - Report test e APK Debug caricati correttamente.
    - Link CI: https://github.com/JackZR86/OONI-Sync/actions/runs/47632162895
  - **Run #21** (Run ID: `46035759783`) su commit `c82eb8307e860cfb20669f7a7cb3b8a188b8abcd` (verifica storica baseline Fase A): **SUCCESS**.
    - Test unitari: 186 superati, 0 falliti, 0 ignorati.
    - Link CI: https://github.com/JackZR86/OONI-Sync/actions/runs/46035759783
  - **Run #18** (Run ID: `43700657405`) su commit `ae0f3674a8c1e997ee956aa704a771749e08982f` (verifica storica Fase 1C.1): **SUCCESS**.
    - Test unitari: 167 superati, 0 falliti, 0 ignorati.
    - Link CI: https://github.com/JackZR86/OONI-Sync/actions/runs/43700657405
- **Attività ancora da svolgere / Prossimi passi:**
  - Pubblicazione su `main` delle correzioni locali della Fase 1C.2: **completata** (`385739cd526e809b2c6017dc99e56683f1befa09`).
  - Verifica CI GitHub Actions successiva alla pubblicazione: **completata** (`Android CI` Run #28, **SUCCESS**).
  - La **Fase 1C.2 è consolidata**; la fase successiva deve ancora essere progettata e non è ancora iniziata.

## 6. Sicurezza e integrità

- Non inserire nel repository password, token, chiavi API, file di configurazione personali o credenziali.
- Non alterare file locali dell'utente, impostazioni Android Studio, file `.local` o segreti.
- Non modificare il workflow GitHub Actions per mascherare fallimenti.
- In caso di conflitto tra workspace AI Studio e GitHub, fermarsi e segnalare il conflitto: non scegliere automaticamente quale versione sovrascrivere.
- In caso di dubbio sulla specifica o sulla sicurezza dei dati, preservare i dati e chiedere una decisione prima di procedere.
