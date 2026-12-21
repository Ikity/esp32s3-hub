package dev.dpass

fun main(){
    val header="2L".toByteArray()
    fun record(name:String,rssi:Int):ByteArray {
        val bytes=name.toByteArray()
        return byteArrayOf(bytes.size.toByte(),rssi.toByte())+bytes
    }
    val name="Дом | 2,4 ГГц"
    val result=header+record(name,-82)+record("A".repeat(32),-53)+record(name,-35)
    check(decodeNetworks(result)==listOf(name to -35,"A".repeat(32) to -53))
    check(decodeNetworks(header).isEmpty())
    for(bad in listOf(result.copyOf(result.size-1),header+record("A".repeat(33),-38),
                       header+byteArrayOf(-1,-30),"2W".toByteArray())){
        check(runCatching{decodeNetworks(bad)}.isFailure)
    }
}
