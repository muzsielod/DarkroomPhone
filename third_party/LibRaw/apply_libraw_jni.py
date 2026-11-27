#!/usr/bin/env python3
"""Apply Darkroom Phone's small JNI bridge adaptations to the pinned LibRaw checkout.

Exact, asserted string replacements are used instead of a line-number-sensitive unified patch:
the upstream C file contains unrelated whitespace that makes generated diffs fragile.
"""
from pathlib import Path
import sys

TARGET = Path(__file__).resolve().parents[1] / "Libraw-Android" / "jni" / "libraw" / "libraw.c"


def replace_once(source: str, old: str, new: str, description: str) -> str:
    count = source.count(old)
    if count != 1:
        raise SystemExit(
            f"{description}: expected exactly one original block, found {count}. "
            "The pinned LibRaw source may have changed."
        )
    return source.replace(old, new, 1)


def main() -> None:
    if not TARGET.is_file():
        raise SystemExit(f"Pinned LibRaw source not found: {TARGET}")

    source = TARGET.read_text(encoding="utf-8")

    old_pixel = (
        "image8[x+y*image->width]=\t0xff000000 | "
        "(image->data[pos]<<16) | (image->data[pos+1]<<8) | (image->data[pos+2]);"
    )
    new_pixel = (
        "image8[x+y*image->width]=\t0xff000000 | "
        "(((unsigned char)image->data[pos])<<16) | "
        "(((unsigned char)image->data[pos+1])<<8) | "
        "((unsigned char)image->data[pos+2]);"
    )
    if old_pixel in source:
        source = replace_once(source, old_pixel, new_pixel, "unsigned 8-bit RGB conversion")
    elif new_pixel not in source:
        raise SystemExit("Unsigned 8-bit RGB conversion block not found.")

    old_declaration = "char* image16=NULL;\n"
    if old_declaration in source:
        source = replace_once(source, old_declaration, "", "obsolete image16 pointer declaration")

    old_function = """JNIEXPORT jlong JNICALL Java_com_tssystems_Libraw_getPixels16(JNIEnv * env, jobject obj){
\tint error;
\timage=decode(&error);
\t__android_log_print(ANDROID_LOG_INFO,"libraw","decode result %d data_size %d",error,image->data_size);
\tif(image!=NULL && image->data_size){
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","image length %d",image->data_size);
\t\tlibraw_recycle(librawData);
\t\tlibrawData=NULL;
\t\timage16=malloc(image->data_size);
\t\tif(image16==NULL){
\t\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","getPixels16 oom");
\t\t\treturn 0;
\t\t}
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","allocated memory");
\t\tmemcpy(image16,image->data,image->data_size);
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","copied pointer");
\t\treturn (jlong)image16;
\t}
\treturn 0;
}"""
    new_function = """JNIEXPORT jshortArray JNICALL Java_com_tssystems_Libraw_getPixels16(JNIEnv * env, jobject obj){
\tint error;
\timage=decode(&error);
\tif(image==NULL){
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","getPixels16 decode failed %d",error);
\t\treturn NULL;
\t}
\tif(image->type!=LIBRAW_IMAGE_BITMAP || image->bits!=16 || image->colors!=3){
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","getPixels16 unexpected format type=%d bits=%d colors=%d",
\t\t\timage->type,image->bits,image->colors);
\t\treturn NULL;
\t}
\tsize_t width=(size_t)image->width, height=(size_t)image->height;
\tif(height!=0 && width>((size_t)-1)/height/3u){
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","getPixels16 sample count overflow");
\t\treturn NULL;
\t}
\tsize_t sample_count=width*height*3u;
\tif(sample_count>(size_t)0x7fffffffU){
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","getPixels16 Java array too large");
\t\treturn NULL;
\t}
\tsize_t expected_bytes=sample_count*sizeof(jshort);
\tif(image->data_size!=expected_bytes){
\t\t__android_log_print(ANDROID_LOG_INFO,"libraw","getPixels16 invalid buffer size");
\t\treturn NULL;
\t}
\tjshortArray output=(*env)->NewShortArray(env,(jsize)sample_count);
\tif(output==NULL) return NULL;
\t(*env)->SetShortArrayRegion(env,output,0,(jsize)sample_count,(const jshort*)image->data);
\treturn output;
}"""
    if old_function in source:
        source = replace_once(source, old_function, new_function, "16-bit JNI decoder")
    elif new_function not in source:
        raise SystemExit("16-bit JNI decoder function not found.")

    old_fbdd = """JNIEXPORT void JNICALL Java_com_tssystems_Libraw_setHalfSize(JNIEnv * env, jobject obj,jboolean half_size){
	librawData->params.half_size=half_size;
}"""
    new_fbdd = old_fbdd + """

JNIEXPORT void JNICALL Java_com_tssystems_Libraw_setFbddNoiseReduction(JNIEnv * env, jobject obj,jint level){
	if(librawData!=NULL){
		if(level<0) level=0;
		if(level>2) level=2;
		libraw_set_fbdd_noiserd(librawData,level);
	}
}"""
    if old_fbdd in source:
        source = replace_once(source, old_fbdd, new_fbdd, "LibRaw FBDD denoising JNI bridge")
    elif new_fbdd not in source:
        raise SystemExit("LibRaw setHalfSize JNI insertion point not found.")

    TARGET.write_text(source, encoding="utf-8", newline="\n")
    print("Applied LibRaw JNI adaptations to", TARGET)


if __name__ == "__main__":
    main()
