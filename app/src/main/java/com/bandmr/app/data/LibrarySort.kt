package com.bandmr.app.data

/** 라이브러리 곡 목록의 정렬 기준. */
enum class LibrarySort(val id: String, val label: String) {
    RECENT("recent", "최신순"),
    OLDEST("oldest", "오래된순"),
    TITLE("title", "이름순");

    companion object {
        fun fromId(id: String?): LibrarySort = entries.firstOrNull { it.id == id } ?: RECENT
    }
}
