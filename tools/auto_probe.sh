#!/bin/zsh
# Beobachtet den Fernseher. Sobald eine Streaming-App 20 s im Vordergrund ist, testet es sie automatisch:
# Bericht -> Pause -> Bericht -> Play -> Bericht -> +30 s -> Bericht. Jede App wird einmal getestet.
# Aufruf: tools/auto_probe.sh <ip> [laufzeit_s]
ip=$1; limit=${2:-1500}; D="$ip:5555"; DIR=${0:A:h}
APPS=(com.netflix.ninja com.amazon.amazonvideo.livingroom com.disney.disneyplus com.apple.atve.androidtv.appletv de.rtli.tvnow com.google.android.youtube.tv)
typeset -A done; cur=""; since=0; start=$SECONDS
OUT="${DIR:h}/ergebnisse/auto_${ip//./-}.txt"; mkdir -p "${OUT:h}"; echo "Start $(date)" >> "$OUT"
while (( SECONDS - start < limit )); do
  fg=$(adb -s $D shell dumpsys activity activities 2>/dev/null | grep -m1 mResumedActivity | grep -oE "u0 [^/ ]+" | cut -c4-)
  if [[ "$fg" != "$cur" ]]; then cur=$fg; since=$SECONDS; echo "$(date +%T) Vordergrund: $fg" | tee -a "$OUT"; fi
  if (( ${APPS[(Ie)$cur]} )) && [[ -z "${done[$cur]}" ]] && (( SECONDS - since >= 20 )); then
    sess=$(adb -s $D shell dumpsys media_session | sed -n "/package=$cur/,/metadata/p" | grep -E "active=|state=" | tr -s ' ' | tr '\n' ' ')
    drm=$(adb -s $D shell dumpsys media.resource_manager | grep -A6 "Pid: $(adb -s $D shell pidof $cur)" | grep -c drm-session)
    if [[ "$sess" == *"state=PlaybackState {state=PLAYING"* || "$drm" -gt 0 ]]; then
      done[$cur]=1
      echo "$(date +%T) TESTE $cur  (Sitzung: $sess | DRM-Sitzung: $drm)" | tee -a "$OUT"
      "$DIR/probe_app.sh" "$ip" "$cur" >> "$OUT" 2>&1
      echo "$(date +%T) FERTIG $cur" | tee -a "$OUT"
    fi
  fi
  sleep 3
done
echo "Ende $(date)" >> "$OUT"
