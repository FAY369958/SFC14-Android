package com.sfc14.app

/**
 * Applies only an explicitly verified official-name -> provider-name mapping.
 * No transliteration, substring, edit-distance or fuzzy matching is performed.
 */
object VerifiedTeamAliases {
    val bundled: Map<String, String> = mapOf(
        "曼城" to "Manchester City",
        "曼彻斯特城" to "Manchester City",
        "曼联" to "Manchester United",
        "曼彻斯特联" to "Manchester United",
        "利物浦" to "Liverpool",
        "阿森纳" to "Arsenal",
        "切尔西" to "Chelsea",
        "热刺" to "Tottenham Hotspur",
        "托特纳姆热刺" to "Tottenham Hotspur",
        "纽卡斯尔联" to "Newcastle United",
        "阿斯顿维拉" to "Aston Villa",
        "布莱顿" to "Brighton & Hove Albion",
        "西汉姆联" to "West Ham United",
        "布伦特福德" to "Brentford",
        "狼队" to "Wolverhampton Wanderers",
        "埃弗顿" to "Everton",
        "诺丁汉森林" to "Nottingham Forest",
        "富勒姆" to "Fulham",
        "水晶宫" to "Crystal Palace",
        "伯恩茅斯" to "AFC Bournemouth",
        "皇家马德里" to "Real Madrid",
        "皇马" to "Real Madrid",
        "巴塞罗那" to "Barcelona",
        "巴萨" to "Barcelona",
        "马德里竞技" to "Atletico Madrid",
        "马竞" to "Atletico Madrid",
        "拜仁慕尼黑" to "Bayern Munich",
        "拜仁" to "Bayern Munich",
        "多特蒙德" to "Borussia Dortmund",
        "勒沃库森" to "Bayer 04 Leverkusen",
        "莱比锡" to "RB Leipzig",
        "巴黎圣日耳曼" to "Paris Saint-Germain",
        "巴黎" to "Paris Saint-Germain",
        "马赛" to "Olympique de Marseille",
        "里昂" to "Olympique Lyon",
        "摩纳哥" to "AS Monaco",
        "国际米兰" to "Inter Milan",
        "国米" to "Inter Milan",
        "AC米兰" to "AC Milan",
        "尤文图斯" to "Juventus",
        "尤文" to "Juventus",
        "那不勒斯" to "Napoli",
        "罗马" to "AS Roma",
        "拉齐奥" to "Lazio",
        "亚特兰大" to "Atalanta",
        "上海海港" to "Shanghai Port",
        "上海申花" to "Shanghai Shenhua",
        "山东泰山" to "Shandong Taishan",
        "北京国安" to "Beijing Guoan",
        "成都蓉城" to "Chengdu Rongcheng",
        "浙江队" to "Zhejiang Professional",
        "天津津门虎" to "Tianjin Jinmen Tiger",
        "河南队" to "Henan FC",
        "武汉三镇" to "Wuhan Three Towns",
        "青岛海牛" to "Qingdao Hainiu",
        "长春亚泰" to "Changchun Yatai",
        "云南玉昆" to "Yunnan Yukun",
        "深圳新鹏城" to "Shenzhen Peng City",
        "大连英博" to "Dalian Yingbo",
        "毕尔巴鄂竞技" to "Athletic Bilbao",
        "皇家社会" to "Real Sociedad",
        "比利亚雷亚尔" to "Villarreal",
        "皇家贝蒂斯" to "Real Betis",
        "塞维利亚" to "Sevilla FC",
        "瓦伦西亚" to "Valencia CF",
        "赫罗纳" to "Girona FC",
        "法兰克福" to "Eintracht Frankfurt",
        "斯图加特" to "VfB Stuttgart",
        "弗赖堡" to "SC Freiburg",
        "沃尔夫斯堡" to "VfL Wolfsburg",
        "门兴格拉德巴赫" to "Borussia Mönchengladbach",
        "霍芬海姆" to "TSG Hoffenheim",
        "美因茨" to "1. FSV Mainz 05",
        "博洛尼亚" to "Bologna",
        "都灵" to "Torino",
        "乌迪内斯" to "Udinese",
        "热那亚" to "Genoa",
        "帕尔马" to "Parma",
        "萨索洛" to "Sassuolo",
        "里尔" to "Lille OSC",
        "尼斯" to "OGC Nice",
        "朗斯" to "RC Lens",
        "雷恩" to "Stade Rennais",
        "斯特拉斯堡" to "RC Strasbourg Alsace",
        "南特" to "FC Nantes"
    )

    fun providerName(
        officialName: String,
        verifiedAliases: Map<String, String>
    ): String {
        require(officialName.isNotBlank()) { "官方球队名称不能为空" }
        val key = normalize(officialName)
        val matches = verifiedAliases.entries.filter { normalize(it.key) == key }
            .map { it.value.trim() }
            .distinct()
        require(matches.size <= 1) { "球队别名映射冲突：$officialName" }
        return matches.singleOrNull()?.also {
            require(it.isNotBlank()) { "球队别名映射目标不能为空" }
        } ?: officialName.trim()
    }

    private fun normalize(value: String): String =
        value.trim().lowercase().replace(Regex("\\s+"), " ")
}
