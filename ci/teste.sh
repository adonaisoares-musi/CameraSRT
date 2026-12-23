#!/usr/bin/env bash
# Roda os testes no emulador. O ffmpeg recebe o SRT no computador, como o OBS faria.
set -u
mkdir -p saida

receber() {
  while true; do
    echo "$(date +%T) ouvindo na porta $1" >> "saida/ffmpeg-$1.log"
    ffmpeg -hide_banner -nostdin -nostats -loglevel info -y -i "srt://0.0.0.0:$1?mode=listener" \
      -c copy -f mpegts "saida/$1-$(date +%s).ts" >> "saida/ffmpeg-$1.log" 2>&1
    rc=$?
    echo "$(date +%T) ffmpeg terminou ($rc)" >> "saida/ffmpeg-$1.log"
    sleep 0.3
  done
}
receber 9000 & R1=$!
receber 9001 & R2=$!

adb shell settings put secure immersive_mode_confirmations confirmed
adb install -g -r app/build/outputs/apk/debug/app-debug.apk
adb install -g -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
falhas=0
rodar() {
  echo "### $1"
  timeout 220 adb shell am instrument -w -r -e class "$1" \
    br.capturasrt.test/androidx.test.runner.AndroidJUnitRunner > saida/t.txt 2>&1
  if [ $? -eq 124 ]; then
    echo "TRAVOU: $1"
    adb shell am force-stop br.capturasrt
  fi
  grep -E "stack=|Error|Exception|^\s+at br\.|^OK \(|Tests run|Time:" saida/t.txt | head -30
  grep -q "^OK (" saida/t.txt || falhas=1
}
rodar br.capturasrt.TallyTest
rodar 'br.capturasrt.TransmissaoTest#transmiteSemAudioComTelasEReinicio'
rodar 'br.capturasrt.TransmissaoTest#transmiteComAudio'
rodar 'br.capturasrt.TransmissaoTest#semServidorMostraOMotivoNaTela'
adb logcat -d > saida/logcat.txt
sleep 3
kill $R1 $R2
pkill -INT ffmpeg
sleep 2

echo "===== logcat ====="
grep -E "AndroidRuntime|ANR in|TestRunner|CameraSRT|VideoEncoder: (stopped|Prepare)|SrtClient|SrtSender|CommandsManager|FATAL" saida/logcat.txt \
  | grep -v -E "wrote |SrtClient: *$|CommandsManager: " | tail -300

echo "===== ffmpeg ====="
for f in saida/ffmpeg-*.log; do
  echo "--- $f"
  grep -E "ouvindo|terminou|Input #|rror|SPS|PPS|non-existing" "$f" | uniq -c | head -30
done

echo "===== gravacoes recebidas pelo ffmpeg ====="
for f in saida/*.ts; do
  echo "$f $(stat -c %s "$f") bytes"
  ffprobe -v error -count_frames -show_entries stream=codec_name,width,height,nb_read_frames,sample_rate,channels -of compact=p=0 "$f"
done

maior() { ls -S saida/$1-*.ts 2>/dev/null | head -1; }
ffprobe -v error -show_entries stream=codec_name,width,height -of csv=p=0 "$(maior 9000)" | grep -q "h264,1920,1080" \
  || { echo "FALHA: sem video 1080p na porta 9000"; falhas=1; }
ffprobe -v error -show_entries stream=codec_name -of csv=p=0 "$(maior 9001)" | grep -q aac \
  || { echo "FALHA: sem audio AAC na porta 9001"; falhas=1; }
ffprobe -v error -show_entries stream=codec_name,width,height -of csv=p=0 "$(maior 9001)" | grep -q "h264,1920,1080" \
  || { echo "FALHA: sem video 1080p junto com o audio"; falhas=1; }
[ "$(ls saida/9000-*.ts 2>/dev/null | wc -l)" -ge 2 ] || { echo "FALHA: a segunda transmissao nao chegou"; falhas=1; }

echo "===== telas ====="
adb pull /sdcard/Android/data/br.capturasrt/files/shots saida/shots
ffmpeg -v error -y -i "$(maior 9000)" -vf "select=eq(n\\,30),scale=640:-2" -frames:v 1 saida/shots/7-recebido.jpg
for f in saida/shots/*.jpg; do
  echo "IMG-BEGIN $(basename "$f")"
  base64 -w 200 "$f"
  echo "IMG-END"
done
exit $falhas
