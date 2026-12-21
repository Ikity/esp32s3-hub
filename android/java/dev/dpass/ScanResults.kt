package dev.dpass

internal fun decodeNetworks(bytes:ByteArray):List<Pair<String,Int>>{
    require(bytes.size in 2..448 && bytes[0] in byteArrayOf(50,51) && bytes[1]==76.toByte())
    val networks=mutableListOf<Pair<String,Int>>()
    var i=2
    while(i<bytes.size){
        val len=bytes[i++].toInt()
        require(len in 1..32 && i+1+len<=bytes.size)
        val signal=bytes[i++].toInt()
        val name=String(bytes,i,len,Charsets.UTF_8)
        if(name.toByteArray().contentEquals(bytes.copyOfRange(i,i+len)))networks.add(name to signal)
        i+=len
    }
    return networks.sortedByDescending{it.second}.distinctBy{it.first}
}
