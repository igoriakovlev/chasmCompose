   ./gradlew :chasmWasm:assembleChasmDist
   
   cd chasmWasm/build/chasm-dist && python3 -m http.server 8765
   
   # open http://localhost:8765/  (console logs tagged [chasm])
