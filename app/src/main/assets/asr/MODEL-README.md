# On-device ASR model (v3.1)

sherpa-onnx streaming zipformer English 20M-class int8 transducer, from the
official sherpa-onnx release `asr-models`:
sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2

Files (renamed from the release's *-epoch-99-avg-1.int8.onnx):
- encoder.int8.onnx  42,845,182 bytes  md5 1bab9f89495c24cb8198e0de2ffb4c90
- decoder.int8.onnx     539,499 bytes  md5 1a24a28b2ad0616acb7ac076f235811e
- joiner.int8.onnx      259,572 bytes  md5 ef8180eb67373d1c08895fe73e1e7353
- tokens.txt              5,048 bytes  md5 1f0910eef8d4c3cd919da96e75bf940c

## Encoder transport split

The 42.8 MB encoder exceeds the GitHub Git Data API's blob-size limit, so it
is NOT stored in the repo as one file. It is split by bytes, in order, into
four parts in this directory:

- encoder.int8.onnx.part0  10,711,296 bytes
- encoder.int8.onnx.part1  10,711,296 bytes
- encoder.int8.onnx.part2  10,711,296 bytes
- encoder.int8.onnx.part3  10,711,294 bytes

Concatenating part0..part3 in order reproduces encoder.int8.onnx exactly:
42,845,182 bytes, md5 1bab9f89495c24cb8198e0de2ffb4c90.

companion/LocalAsr.kt reassembles the encoder (and copies decoder, joiner and
tokens) from assets into filesDir/asr/ on first use, verifies the reassembled
size, and loads the recognizer from those real files. If reassembly fails or
the size does not match, local ASR is treated as unavailable (no crash).

Used by companion/LocalAsr.kt as the offline fallback recognizer.
