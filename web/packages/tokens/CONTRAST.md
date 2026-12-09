# Contrastes WCAG des tokens

Généré par `src/contrast.test.ts` (mise à jour : `pnpm -C web/packages/tokens test -u`).
Seuils : 4.5:1 texte (AA) ; 3:1 anneau de focus et placeholders (`subtle-foreground`, jamais pour du contenu).

## G « Graphite » — sombre

| Texte | Fond | Ratio | Seuil | Note |
|---|---|---:|---:|---|
| foreground `#EDEEF1` | background | 16.77 | 4.5 | ok |
| muted-foreground `#A0A5AE` | background | 7.82 | 4.5 | ok |
| foreground `#EDEEF1` | surface-1 | 16.11 | 4.5 | ok |
| muted-foreground `#A0A5AE` | surface-1 | 7.51 | 4.5 | ok |
| foreground `#EDEEF1` | surface-2 | 15.14 | 4.5 | ok |
| muted-foreground `#A0A5AE` | surface-2 | 7.06 | 4.5 | ok |
| foreground `#EDEEF1` | surface-3 | 13.83 | 4.5 | ok |
| muted-foreground `#A0A5AE` | surface-3 | 6.45 | 4.5 | ok |
| foreground `#EDEEF1` | popover | 15.14 | 4.5 | ok |
| muted-foreground `#A0A5AE` | popover | 7.06 | 4.5 | ok |
| foreground `#EDEEF1` | sidebar | 17.20 | 4.5 | ok |
| muted-foreground `#A0A5AE` | sidebar | 8.02 | 4.5 | ok |
| primary-text `#AEB3FD` | background | 9.85 | 4.5 | ok |
| primary-text `#AEB3FD` | surface-1 | 9.46 | 4.5 | ok |
| primary-text `#AEB3FD` | surface-2 | 8.89 | 4.5 | ok |
| signal-text `#AEB3FD` | background | 9.85 | 4.5 | ok |
| signal-text `#AEB3FD` | surface-1 | 9.46 | 4.5 | ok |
| signal-text `#AEB3FD` | surface-2 | 8.89 | 4.5 | ok |
| agent-text `#DD8FE9` | background | 8.48 | 4.5 | ok |
| agent-text `#DD8FE9` | surface-1 | 8.15 | 4.5 | ok |
| agent-text `#DD8FE9` | surface-2 | 7.66 | 4.5 | ok |
| success-text `#35D399` | background | 10.10 | 4.5 | ok |
| success-text `#35D399` | surface-1 | 9.70 | 4.5 | ok |
| success-text `#35D399` | surface-2 | 9.11 | 4.5 | ok |
| info-text `#60A5FA` | background | 7.64 | 4.5 | ok |
| info-text `#60A5FA` | surface-1 | 7.34 | 4.5 | ok |
| info-text `#60A5FA` | surface-2 | 6.90 | 4.5 | ok |
| warning-text `#FF9F43` | background | 9.51 | 4.5 | ok |
| warning-text `#FF9F43` | surface-1 | 9.13 | 4.5 | ok |
| warning-text `#FF9F43` | surface-2 | 8.58 | 4.5 | ok |
| danger-text `#FF6363` | background | 6.66 | 4.5 | ok |
| danger-text `#FF6363` | surface-1 | 6.40 | 4.5 | ok |
| danger-text `#FF6363` | surface-2 | 6.01 | 4.5 | ok |
| scheduled-text `#F4C352` | background | 11.79 | 4.5 | ok |
| scheduled-text `#F4C352` | surface-1 | 11.32 | 4.5 | ok |
| scheduled-text `#F4C352` | surface-2 | 10.64 | 4.5 | ok |
| primary-text `#AEB3FD` | primary-subtle / background | 8.40 | 4.5 | ok · badge teinté |
| primary-text `#AEB3FD` | primary-subtle / surface-1 | 8.40 | 4.5 | ok · badge teinté |
| signal-text `#AEB3FD` | signal-subtle / background | 8.40 | 4.5 | ok · badge teinté |
| signal-text `#AEB3FD` | signal-subtle / surface-1 | 8.40 | 4.5 | ok · badge teinté |
| agent-text `#DD8FE9` | agent-subtle / background | 7.16 | 4.5 | ok · badge teinté |
| agent-text `#DD8FE9` | agent-subtle / surface-1 | 7.16 | 4.5 | ok · badge teinté |
| success-text `#35D399` | success-subtle / background | 8.36 | 4.5 | ok · badge teinté |
| success-text `#35D399` | success-subtle / surface-1 | 8.36 | 4.5 | ok · badge teinté |
| info-text `#60A5FA` | info-subtle / background | 6.52 | 4.5 | ok · badge teinté |
| info-text `#60A5FA` | info-subtle / surface-1 | 6.52 | 4.5 | ok · badge teinté |
| warning-text `#FF9F43` | warning-subtle / background | 7.92 | 4.5 | ok · badge teinté |
| warning-text `#FF9F43` | warning-subtle / surface-1 | 7.92 | 4.5 | ok · badge teinté |
| danger-text `#FF6363` | danger-subtle / background | 5.76 | 4.5 | ok · badge teinté |
| danger-text `#FF6363` | danger-subtle / surface-1 | 5.76 | 4.5 | ok · badge teinté |
| scheduled-text `#F4C352` | scheduled-subtle / background | 9.58 | 4.5 | ok · badge teinté |
| scheduled-text `#F4C352` | scheduled-subtle / surface-1 | 9.58 | 4.5 | ok · badge teinté |
| foreground `#EDEEF1` | primary-subtle / surface-1 | 14.31 | 4.5 | ok · élément actif |
| foreground `#EDEEF1` | signal-subtle / surface-1 | 14.31 | 4.5 | ok · ligne sélectionnée |
| primary-foreground `#FFFFFF` | primary | 4.97 | 4.5 | ok · bouton principal |
| signal-foreground `#FFFFFF` | signal | 4.97 | 4.5 | ok · bouton / aplat signal |
| agent-foreground `#0C0D10` | agent | 8.48 | 4.5 | ok · bouton agent |
| danger-foreground `#0C0D10` | danger | 6.66 | 4.5 | ok · bouton destructif |
| subtle-foreground `#70757D` | background | 4.17 | 3 | ok · placeholders uniquement |
| subtle-foreground `#70757D` | surface-1 | 4.00 | 3 | ok · placeholders uniquement |
| subtle-foreground `#70757D` | surface-2 | 3.76 | 3 | ok · placeholders uniquement |
| input `#5F636D` | background | 3.23 | 3 | ok · bordure de champ (non textuel) |
| input `#5F636D` | surface-1 | 3.11 | 3 | ok · bordure de champ (non textuel) |
| ring `#AEB3FD` | background | 9.85 | 3 | ok · focus (non textuel) |
| ring `#AEB3FD` | surface-1 | 9.46 | 3 | ok · focus (non textuel) |
| ring `#AEB3FD` | sidebar | 10.10 | 3 | ok · focus (non textuel) |
| info `#60A5FA` | info-subtle / surface-1 | 6.52 | 3 | ok · point de pastille (non textuel) |
| success `#35D399` | success-subtle / surface-1 | 8.36 | 3 | ok · point de pastille (non textuel) |
| danger `#FF6363` | danger-subtle / surface-1 | 5.76 | 3 | ok · point de pastille (non textuel) |
| warning `#FF9F43` | warning-subtle / surface-1 | 7.92 | 3 | ok · point de pastille (non textuel) |
| scheduled `#F4C352` | scheduled-subtle / surface-1 | 9.58 | 3 | ok · point de pastille (non textuel) |
| signal-text `#AEB3FD` | sidebar | 10.10 | 4.5 | ok · entrée active (barre latérale) |
| signal-text `#AEB3FD` | sidebar-accent | 8.12 | 4.5 | ok · entrée active (barre latérale) |
| chart-1 `#C5F23E` | background | 14.94 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-1 `#C5F23E` | surface-1 | 14.34 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-1 `#C5F23E` | surface-2 | 13.48 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-2 `#3082F6` | background | 5.23 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-2 `#3082F6` | surface-1 | 5.02 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-2 `#3082F6` | surface-2 | 4.72 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-3 `#EC30A3` | background | 5.08 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-3 `#EC30A3` | surface-1 | 4.88 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-3 `#EC30A3` | surface-2 | 4.59 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-4 `#FB9437` | background | 8.66 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-4 `#FB9437` | surface-1 | 8.32 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-4 `#FB9437` | surface-2 | 7.82 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-5 `#47D6CF` | background | 10.91 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-5 `#47D6CF` | surface-1 | 10.48 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-5 `#47D6CF` | surface-2 | 9.85 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| ansi-black `#808085` | background | 4.91 | 4.5 | ok · logs |
| ansi-black `#808085` | surface-1 | 4.71 | 4.5 | ok · logs |
| ansi-bright-black `#98989D` | background | 6.73 | 4.5 | ok · logs |
| ansi-bright-black `#98989D` | surface-1 | 6.46 | 4.5 | ok · logs |
| ansi-red `#FA6863` | background | 6.70 | 4.5 | ok · logs |
| ansi-red `#FA6863` | surface-1 | 6.44 | 4.5 | ok · logs |
| ansi-bright-red `#FF9088` | background | 8.86 | 4.5 | ok · logs |
| ansi-bright-red `#FF9088` | surface-1 | 8.51 | 4.5 | ok · logs |
| ansi-green `#52CD86` | background | 9.61 | 4.5 | ok · logs |
| ansi-green `#52CD86` | surface-1 | 9.23 | 4.5 | ok · logs |
| ansi-bright-green `#77E5A2` | background | 12.53 | 4.5 | ok · logs |
| ansi-bright-green `#77E5A2` | surface-1 | 12.03 | 4.5 | ok · logs |
| ansi-yellow `#EBC751` | background | 11.88 | 4.5 | ok · logs |
| ansi-yellow `#EBC751` | surface-1 | 11.41 | 4.5 | ok · logs |
| ansi-bright-yellow `#FAE277` | background | 14.93 | 4.5 | ok · logs |
| ansi-bright-yellow `#FAE277` | surface-1 | 14.34 | 4.5 | ok · logs |
| ansi-blue `#5AACED` | background | 7.91 | 4.5 | ok · logs |
| ansi-blue `#5AACED` | surface-1 | 7.60 | 4.5 | ok · logs |
| ansi-bright-blue `#80C5FF` | background | 10.50 | 4.5 | ok · logs |
| ansi-bright-blue `#80C5FF` | surface-1 | 10.08 | 4.5 | ok · logs |
| ansi-magenta `#E282DA` | background | 7.83 | 4.5 | ok · logs |
| ansi-magenta `#E282DA` | surface-1 | 7.52 | 4.5 | ok · logs |
| ansi-bright-magenta `#F4A5EC` | background | 10.54 | 4.5 | ok · logs |
| ansi-bright-magenta `#F4A5EC` | surface-1 | 10.12 | 4.5 | ok · logs |
| ansi-cyan `#56D3DA` | background | 10.83 | 4.5 | ok · logs |
| ansi-cyan `#56D3DA` | surface-1 | 10.40 | 4.5 | ok · logs |
| ansi-bright-cyan `#80ECF1` | background | 14.01 | 4.5 | ok · logs |
| ansi-bright-cyan `#80ECF1` | surface-1 | 13.46 | 4.5 | ok · logs |
| ansi-white `#D7D7DB` | background | 13.51 | 4.5 | ok · logs |
| ansi-white `#D7D7DB` | surface-1 | 12.98 | 4.5 | ok · logs |
| ansi-bright-white `#FAFAFA` | background | 18.59 | 4.5 | ok · logs |
| ansi-bright-white `#FAFAFA` | surface-1 | 17.85 | 4.5 | ok · logs |

## G « Graphite » — clair

| Texte | Fond | Ratio | Seuil | Note |
|---|---|---:|---:|---|
| foreground `#13161D` | background | 17.60 | 4.5 | ok |
| muted-foreground `#585E68` | background | 6.36 | 4.5 | ok |
| foreground `#13161D` | surface-1 | 18.11 | 4.5 | ok |
| muted-foreground `#585E68` | surface-1 | 6.54 | 4.5 | ok |
| foreground `#13161D` | surface-2 | 16.46 | 4.5 | ok |
| muted-foreground `#585E68` | surface-2 | 5.94 | 4.5 | ok |
| foreground `#13161D` | surface-3 | 15.10 | 4.5 | ok |
| muted-foreground `#585E68` | surface-3 | 5.45 | 4.5 | ok |
| foreground `#13161D` | popover | 18.11 | 4.5 | ok |
| muted-foreground `#585E68` | popover | 6.54 | 4.5 | ok |
| foreground `#13161D` | sidebar | 16.46 | 4.5 | ok |
| muted-foreground `#585E68` | sidebar | 5.94 | 4.5 | ok |
| primary-text `#5648D0` | background | 6.31 | 4.5 | ok |
| primary-text `#5648D0` | surface-1 | 6.49 | 4.5 | ok |
| primary-text `#5648D0` | surface-2 | 5.90 | 4.5 | ok |
| signal-text `#5648D0` | background | 6.31 | 4.5 | ok |
| signal-text `#5648D0` | surface-1 | 6.49 | 4.5 | ok |
| signal-text `#5648D0` | surface-2 | 5.90 | 4.5 | ok |
| agent-text `#9827A0` | background | 6.53 | 4.5 | ok |
| agent-text `#9827A0` | surface-1 | 6.72 | 4.5 | ok |
| agent-text `#9827A0` | surface-2 | 6.11 | 4.5 | ok |
| success-text `#007453` | background | 5.67 | 4.5 | ok |
| success-text `#007453` | surface-1 | 5.83 | 4.5 | ok |
| success-text `#007453` | surface-2 | 5.30 | 4.5 | ok |
| info-text `#0C63C4` | background | 5.66 | 4.5 | ok |
| info-text `#0C63C4` | surface-1 | 5.83 | 4.5 | ok |
| info-text `#0C63C4` | surface-2 | 5.30 | 4.5 | ok |
| warning-text `#A94702` | background | 5.66 | 4.5 | ok |
| warning-text `#A94702` | surface-1 | 5.82 | 4.5 | ok |
| warning-text `#A94702` | surface-2 | 5.29 | 4.5 | ok |
| danger-text `#C4232B` | background | 5.63 | 4.5 | ok |
| danger-text `#C4232B` | surface-1 | 5.79 | 4.5 | ok |
| danger-text `#C4232B` | surface-2 | 5.26 | 4.5 | ok |
| scheduled-text `#875D13` | background | 5.68 | 4.5 | ok |
| scheduled-text `#875D13` | surface-1 | 5.85 | 4.5 | ok |
| scheduled-text `#875D13` | surface-2 | 5.32 | 4.5 | ok |
| primary-text `#5648D0` | primary-subtle / background | 5.47 | 4.5 | ok · badge teinté |
| primary-text `#5648D0` | primary-subtle / surface-1 | 5.47 | 4.5 | ok · badge teinté |
| signal-text `#5648D0` | signal-subtle / background | 5.47 | 4.5 | ok · badge teinté |
| signal-text `#5648D0` | signal-subtle / surface-1 | 5.47 | 4.5 | ok · badge teinté |
| agent-text `#9827A0` | agent-subtle / background | 5.27 | 4.5 | ok · badge teinté |
| agent-text `#9827A0` | agent-subtle / surface-1 | 5.27 | 4.5 | ok · badge teinté |
| success-text `#007453` | success-subtle / background | 4.66 | 4.5 | ok · badge teinté |
| success-text `#007453` | success-subtle / surface-1 | 4.66 | 4.5 | ok · badge teinté |
| info-text `#0C63C4` | info-subtle / background | 4.64 | 4.5 | ok · badge teinté |
| info-text `#0C63C4` | info-subtle / surface-1 | 4.64 | 4.5 | ok · badge teinté |
| warning-text `#A94702` | warning-subtle / background | 4.66 | 4.5 | ok · badge teinté |
| warning-text `#A94702` | warning-subtle / surface-1 | 4.66 | 4.5 | ok · badge teinté |
| danger-text `#C4232B` | danger-subtle / background | 4.61 | 4.5 | ok · badge teinté |
| danger-text `#C4232B` | danger-subtle / surface-1 | 4.61 | 4.5 | ok · badge teinté |
| scheduled-text `#875D13` | scheduled-subtle / background | 4.83 | 4.5 | ok · badge teinté |
| scheduled-text `#875D13` | scheduled-subtle / surface-1 | 4.83 | 4.5 | ok · badge teinté |
| foreground `#13161D` | primary-subtle / surface-1 | 15.24 | 4.5 | ok · élément actif |
| foreground `#13161D` | signal-subtle / surface-1 | 15.24 | 4.5 | ok · ligne sélectionnée |
| primary-foreground `#FFFFFF` | primary | 6.21 | 4.5 | ok · bouton principal |
| signal-foreground `#FFFFFF` | signal | 6.21 | 4.5 | ok · bouton / aplat signal |
| agent-foreground `#FFFFFF` | agent | 6.72 | 4.5 | ok · bouton agent |
| danger-foreground `#FFFFFF` | danger | 5.79 | 4.5 | ok · bouton destructif |
| subtle-foreground `#858992` | background | 3.40 | 3 | ok · placeholders uniquement |
| subtle-foreground `#858992` | surface-1 | 3.50 | 3 | ok · placeholders uniquement |
| subtle-foreground `#858992` | surface-2 | 3.18 | 3 | ok · placeholders uniquement |
| input `#8B8F98` | background | 3.14 | 3 | ok · bordure de champ (non textuel) |
| input `#8B8F98` | surface-1 | 3.23 | 3 | ok · bordure de champ (non textuel) |
| ring `#594BD3` | background | 6.04 | 3 | ok · focus (non textuel) |
| ring `#594BD3` | surface-1 | 6.21 | 3 | ok · focus (non textuel) |
| ring `#594BD3` | sidebar | 5.65 | 3 | ok · focus (non textuel) |
| info `#0C63C4` | info-subtle / surface-1 | 4.64 | 3 | ok · point de pastille (non textuel) |
| success `#047857` | success-subtle / surface-1 | 4.39 | 3 | ok · point de pastille (non textuel) |
| danger `#C4232B` | danger-subtle / surface-1 | 4.61 | 3 | ok · point de pastille (non textuel) |
| warning `#B04A02` | warning-subtle / surface-1 | 4.40 | 3 | ok · point de pastille (non textuel) |
| scheduled `#AB7306` | scheduled-subtle / surface-1 | 3.33 | 3 | ok · point de pastille (non textuel) |
| signal-text `#5648D0` | sidebar | 5.90 | 4.5 | ok · entrée active (barre latérale) |
| signal-text `#5648D0` | sidebar-accent | 5.41 | 4.5 | ok · entrée active (barre latérale) |
| chart-1 `#4B6E01` | background | 5.77 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-1 `#4B6E01` | surface-1 | 5.94 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-1 `#4B6E01` | surface-2 | 5.40 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-2 `#1A83DB` | background | 3.84 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-2 `#1A83DB` | surface-1 | 3.95 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-2 `#1A83DB` | surface-2 | 3.59 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-3 `#96026D` | background | 8.06 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-3 `#96026D` | surface-1 | 8.30 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-3 `#96026D` | surface-2 | 7.54 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-4 `#BB7962` | background | 3.38 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-4 `#BB7962` | surface-1 | 3.48 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-4 `#BB7962` | surface-2 | 3.16 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-5 `#034A2E` | background | 10.16 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-5 `#034A2E` | surface-1 | 10.45 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| chart-5 `#034A2E` | surface-2 | 9.50 | 3 | ok · tracé de graphique (non textuel, 1.4.11) |
| ansi-black `#2D2D33` | background | 13.27 | 4.5 | ok · logs |
| ansi-black `#2D2D33` | surface-1 | 13.66 | 4.5 | ok · logs |
| ansi-bright-black `#4C4C52` | background | 8.24 | 4.5 | ok · logs |
| ansi-bright-black `#4C4C52` | surface-1 | 8.48 | 4.5 | ok · logs |
| ansi-red `#C21725` | background | 5.94 | 4.5 | ok · logs |
| ansi-red `#C21725` | surface-1 | 6.12 | 4.5 | ok · logs |
| ansi-bright-red `#B00A1D` | background | 7.03 | 4.5 | ok · logs |
| ansi-bright-red `#B00A1D` | surface-1 | 7.23 | 4.5 | ok · logs |
| ansi-green `#027743` | background | 5.49 | 4.5 | ok · logs |
| ansi-green `#027743` | surface-1 | 5.65 | 4.5 | ok · logs |
| ansi-bright-green `#026A3B` | background | 6.55 | 4.5 | ok · logs |
| ansi-bright-green `#026A3B` | surface-1 | 6.74 | 4.5 | ok · logs |
| ansi-yellow `#8C6302` | background | 5.20 | 4.5 | ok · logs |
| ansi-yellow `#8C6302` | surface-1 | 5.36 | 4.5 | ok · logs |
| ansi-bright-yellow `#7E5901` | background | 6.17 | 4.5 | ok · logs |
| ansi-bright-yellow `#7E5901` | surface-1 | 6.35 | 4.5 | ok · logs |
| ansi-blue `#0961BB` | background | 5.91 | 4.5 | ok · logs |
| ansi-blue `#0961BB` | surface-1 | 6.08 | 4.5 | ok · logs |
| ansi-bright-blue `#0156A9` | background | 7.02 | 4.5 | ok · logs |
| ansi-bright-blue `#0156A9` | surface-1 | 7.23 | 4.5 | ok · logs |
| ansi-magenta `#A32B9E` | background | 5.99 | 4.5 | ok · logs |
| ansi-magenta `#A32B9E` | surface-1 | 6.17 | 4.5 | ok · logs |
| ansi-bright-magenta `#961A91` | background | 7.13 | 4.5 | ok · logs |
| ansi-bright-magenta `#961A91` | surface-1 | 7.34 | 4.5 | ok · logs |
| ansi-cyan `#047685` | background | 5.16 | 4.5 | ok · logs |
| ansi-cyan `#047685` | surface-1 | 5.31 | 4.5 | ok · logs |
| ansi-bright-cyan `#006A77` | background | 6.14 | 4.5 | ok · logs |
| ansi-bright-cyan `#006A77` | surface-1 | 6.32 | 4.5 | ok · logs |
| ansi-white `#626269` | background | 5.84 | 4.5 | ok · logs |
| ansi-white `#626269` | surface-1 | 6.01 | 4.5 | ok · logs |
| ansi-bright-white `#1A1A1F` | background | 16.84 | 4.5 | ok · logs |
| ansi-bright-white `#1A1A1F` | surface-1 | 17.33 | 4.5 | ok · logs |

## Séries de graphiques sous daltonisme

ΔE OKLab × 100 entre chaque paire de séries, par vision simulée (matrices de Machado 2009, sévérité 1, en sRGB linéaire — `src/cvd.ts`). Seuil : 10 pour TOUTES les paires. La couleur n'est jamais seule dans un graphique (forme de repère, tirets, libellés directs — WCAG 1.4.1).

### G « Graphite » — sombre

Série : chart-1 `#C5F23E` · chart-2 `#3082F6` · chart-3 `#EC30A3` · chart-4 `#FB9437` · chart-5 `#47D6CF`

| Paire | normale | deutéranopie | protanopie | tritanopie |
|---|---:|---:|---:|---:|
| chart-1 / chart-2 | 45.6 | 46.9 | 44.1 | 28.0 |
| chart-1 / chart-3 | 48.2 | 31.9 | 46.4 | 37.5 |
| chart-1 / chart-4 | 24.1 | 13.4 | 21.8 | 24.5 |
| chart-1 / chart-5 | 21.4 | 22.1 | 20.4 | 14.9 |
| chart-2 / chart-3 | 30.9 | 18.3 | 14.1 | 35.0 |
| chart-2 / chart-4 | 37.2 | 37.9 | 30.8 | 28.6 |
| chart-2 / chart-5 | 25.7 | 26.1 | 25.7 | 17.4 |
| chart-3 / chart-4 | 26.5 | 20.9 | 27.5 | 13.2 |
| chart-3 / chart-5 | 38.9 | 14.7 | 31.6 | 41.6 |
| chart-4 / chart-5 | 25.9 | 17.4 | 19.8 | 30.4 |

Minimum : 13.2 (seuil 10).

### G « Graphite » — clair

Série : chart-1 `#4B6E01` · chart-2 `#1A83DB` · chart-3 `#96026D` · chart-4 `#BB7962` · chart-5 `#034A2E`

| Paire | normale | deutéranopie | protanopie | tritanopie |
|---|---:|---:|---:|---:|
| chart-1 / chart-2 | 27.5 | 26.8 | 27.3 | 15.0 |
| chart-1 / chart-3 | 30.6 | 13.6 | 23.3 | 21.9 |
| chart-1 / chart-4 | 21.4 | 15.4 | 11.1 | 21.0 |
| chart-1 / chart-5 | 15.2 | 15.6 | 14.3 | 13.3 |
| chart-2 / chart-3 | 29.9 | 18.2 | 26.7 | 33.1 |
| chart-2 / chart-4 | 24.5 | 23.3 | 18.9 | 22.2 |
| chart-2 / chart-5 | 29.9 | 28.9 | 30.8 | 26.1 |
| chart-3 / chart-4 | 24.6 | 21.5 | 26.6 | 20.3 |
| chart-3 / chart-5 | 28.4 | 11.0 | 12.4 | 26.1 |
| chart-4 / chart-5 | 31.6 | 29.0 | 22.1 | 33.1 |

Minimum : 11.0 (seuil 10).
