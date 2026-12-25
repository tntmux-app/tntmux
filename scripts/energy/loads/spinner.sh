#!/usr/bin/env bash
# A box-drawn status panel whose spinner and timer redraw in place about 12 times a second.
frames="⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
start=$(date +%s)
i=0
printf "\033[?25l"
while :; do
  if ((i % 120 == 0)); then
    cols=$(tput cols)
    w=$((cols > 50 ? 46 : cols - 4))
    rule=""
    for ((c = 0; c < w; c++)); do rule+="─"; done
    printf "\033[H\033[2J\033[2;2H╭%s╮" "$rule"
    for r in 3 4 5; do printf "\033[%d;2H│%*s│" "$r" "$w" ""; done
    printf "\033[6;2H╰%s╯\033[8;2HTasks: build ✓  tests ✓  lint …" "$rule"
  fi
  printf "\033[4;4H\033[1;36m%s\033[0m Working… \033[2m(%ds · esc to interrupt)\033[0m" \
    "${frames:$((i % 10)):1}" "$(($(date +%s) - start))"
  i=$((i + 1))
  sleep 0.083
done
