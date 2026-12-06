# A theme's colors: record-all.sh records this once for each theme, as
# theme-NAME, with the theme and every kind of symbol colored in the config.

Wait /\$ $/
Type "neorepl"
Enter
Wait /user=> $/
Sleep 0.8

Type "(defn brew"
Enter
Type "\"Makes a drink, and says so.\""
Enter
Type "[drink shots]"
Enter
Type "(when (instance? Long shots) ; no half shots"
Enter
Type "(println \"Brewing\" (name drink))"
Enter
Type "{:drink drink :shots shots :code (re-find #\"\\w+\" (str drink))}))"
Sleep 1.2
Enter
Wait /#'user\/brew/
Sleep 1

Type "(brew :latte 2)"
Sleep 0.6
Enter
Wait /:code/
Sleep 1.5

Type "(brew :mocha (/ 1 0))"
Sleep 0.6
Enter
Wait /Divide by zero/
Sleep 1.5

Type ",doc brew"
Enter
Wait /says so\./
Sleep 3
