# LuceneWordCompleter

Apache Lucene's FuzzySuggester and JLine 3 combine to provide frequency-weighted predictive text in a Java terminal application. JLine 3 intercepts character insertion and deletion to dynamically provide new word candidates as the user types. 

This project is setup to use Google's 20,000 word english text file so it must be downloaded. 

Prerequisite commands: 
```
./gradlew copyLibs
./gradlew processWords
```
Compile command:
```
./gradlew build
```
Alternative compile command: 
```
javac -cp "lib/*" -d out src/main/java/LuceneTerminalCompleter.java
```
Run command:

```
java -cp "out:lib/*" LuceneTerminalCompleter google-20000-english.txt
```
