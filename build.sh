mkdir out
# change the java version to the one you have
# min of java 17 or newer
javac --release 21 -d out src/CrawlTest.java

echo "Main-Class: CrawlTest" > manifest.txt

jar cfm crawltest.jar manifest.txt -C out .
