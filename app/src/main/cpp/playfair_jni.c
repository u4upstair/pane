#include <jni.h>
#include <string.h>
#include "playfair/playfair.h"

/*
 * byte[] Playfair.decrypt(byte[] keyMessage164, byte[] ekey72)
 * Returns the 16-byte AES key, or null on bad input.
 */
JNIEXPORT jbyteArray JNICALL
Java_dev_pane_receiver_Playfair_decrypt(JNIEnv *env, jclass clazz,
                                             jbyteArray keyMessage, jbyteArray ekey)
{
    if (keyMessage == NULL || ekey == NULL) return NULL;
    if ((*env)->GetArrayLength(env, keyMessage) != 164) return NULL;
    if ((*env)->GetArrayLength(env, ekey) != 72) return NULL;

    unsigned char msg[164];
    unsigned char enc[72];
    unsigned char out[16];
    memset(out, 0, sizeof(out));

    (*env)->GetByteArrayRegion(env, keyMessage, 0, 164, (jbyte *) msg);
    (*env)->GetByteArrayRegion(env, ekey, 0, 72, (jbyte *) enc);

    playfair_decrypt(msg, enc, out);

    jbyteArray result = (*env)->NewByteArray(env, 16);
    if (result == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, result, 0, 16, (jbyte *) out);
    return result;
}
